package to.bitkit.repositories

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import com.synonym.bitkitcore.ActivityTags
import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.PreActivityMetadata
import com.synonym.paykit.PaykitException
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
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
import kotlinx.coroutines.yield
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doAnswer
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
import to.bitkit.data.HwWalletData
import to.bitkit.data.HwWalletRename
import to.bitkit.data.HwWalletStore
import to.bitkit.data.PaykitOutboundDeliveryStore
import to.bitkit.data.PrivatePaykitReservationData
import to.bitkit.data.PrivatePaykitReservationStore
import to.bitkit.data.ProfileRemovalStore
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
import to.bitkit.data.backup.UsdtRecoveryBackupStore
import to.bitkit.data.backup.UsdtRecoveryBackupV1
import to.bitkit.data.backup.VssBackupClient
import to.bitkit.data.backup.VssBackupClientLdk
import to.bitkit.data.backup.VssClientCoordinator
import to.bitkit.data.backup.VssMergeConflict
import to.bitkit.data.backup.VssReadLimit
import to.bitkit.data.backup.VssReadTimedOut
import to.bitkit.data.dao.TransferDao
import to.bitkit.data.entities.TransferEntity
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.WalletBackupRestorePendingError
import to.bitkit.data.serializers.AppCacheSerializer
import to.bitkit.data.withPublicSharingDisabledForRestore
import to.bitkit.di.json
import to.bitkit.env.Env
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.ActivityBackupV1
import to.bitkit.models.BackupCategory
import to.bitkit.models.BackupItemStatus
import to.bitkit.models.FxRate
import to.bitkit.models.KnownDevice
import to.bitkit.models.MetadataBackupV1
import to.bitkit.models.PaykitAllowanceStateBackup
import to.bitkit.models.PaykitPaymentStateBackup
import to.bitkit.models.PaykitUsdtStateBackup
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
import to.bitkit.models.tagRowIds
import to.bitkit.onchain.OnchainAccount
import to.bitkit.onchain.OnchainAddress
import to.bitkit.onchain.OnchainKeychain
import to.bitkit.onchain.OnchainRevealFloorData
import to.bitkit.onchain.OnchainRevealFloorStore
import to.bitkit.onchain.OnchainWalletFloors
import to.bitkit.onchain.OnchainWalletService
import to.bitkit.services.ActivityBackupSnapshot
import to.bitkit.services.PaykitSdkOperationLock
import to.bitkit.services.PaykitSdkService
import to.bitkit.services.PreActivityMetadataMerge
import to.bitkit.services.SparkError
import to.bitkit.services.UsdtService
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.InMemoryDataStore
import to.bitkit.test.connectionRecoveryFixture
import to.bitkit.test.idleOnchainStarter
import to.bitkit.usecases.WipeStep
import to.bitkit.usecases.WipeStepFailed
import to.bitkit.usecases.WipeWalletUseCase
import to.bitkit.utils.AppError
import to.bitkit.utils.jsonLogOf
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Provider
import kotlin.coroutines.CoroutineContext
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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTime::class)
class BackupRepoTest : BaseUnitTest() {
    private val onchainStarter = idleOnchainStarter()
    private var floorsError: Throwable? = null
    private var floorsWriteError: Throwable? = null
    private val floorData = InMemoryDataStore(OnchainRevealFloorData())
    private val floorStore = OnchainRevealFloorStore(
        object : DataStore<OnchainRevealFloorData> by floorData {
            override val data = floorData.data.onEach { floorsError?.let { error -> throw error } }

            override suspend fun updateData(
                transform: suspend (OnchainRevealFloorData) -> OnchainRevealFloorData,
            ): OnchainRevealFloorData {
                floorsWriteError?.let { throw it }
                return floorData.updateData(transform)
            }
        }
    )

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
    private var identityRestorationSettled = false
    private val paykitSdkService = mock<PaykitSdkService>()
    private val privatePaykitRepo = mock<PrivatePaykitRepo>()
    private val privatePaykitAddressReservationRepo = mock<PrivatePaykitAddressReservationRepo>()
    private val paykitPaymentProofRepo = mock<PaykitPaymentProofRepo>()
    private val usdtRepo = mock<UsdtRepo>()
    private val paykitUsdtPaymentRepo = mock<PaykitUsdtPaymentRepo>()
    private val paykitPaymentProofStore = mock<PaykitPaymentProofStore>()
    private val paykitPaymentRequestRepo = mock<PaykitPaymentRequestRepo>()
    private val paykitPresentationStore = mock<PaykitPaymentRequestPresentationStore>()
    private val paykitAllowanceStore = mock<PaykitAllowanceStore>()
    private val paykitAllowanceExecutor = mock<PaykitAllowanceExecutor>()
    private val walletRepo = mock<WalletRepo>()
    private val paykitOutboundDeliveryStore = mock<PaykitOutboundDeliveryStore>()
    private val keychain = mock<Keychain>()
    private val onchainSendAttemptStore = mock<OnchainSendAttemptStore>()
    private val sparkRepo = mock<SparkRepo>()
    private val onchainWallet = mock<OnchainWalletService>()
    private val exitStateGeneration = MutableStateFlow(0L)
    private val vssStoreIdProvider = mock<to.bitkit.data.backup.VssStoreIdProvider>()
    private val preActivityMetadataRepo = mock<PreActivityMetadataRepo>()
    private val clock = mock<Clock>()
    private val db = mock<AppDb>()
    private val transferDao = mock<TransferDao>()
    private val transferRepo = mock<TransferRepo>()

    // Metadata writes compare against a known set of held tag rows, so only the tests about it back up activities.
    private val cacheData = MutableStateFlow(
        AppCacheData(backupStatuses = mapOf(BackupCategory.METADATA to BackupItemStatus(heldTagRowIds = emptySet())))
    )
    private val settingsData = MutableStateFlow(SettingsData())
    private val widgetsData = MutableStateFlow(WidgetsData())
    private val hwWalletData = MutableStateFlow(HwWalletData())

    private val paymentSubmissionActive = MutableStateFlow(false)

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
        whenever(paykitSdkService.isPaymentSubmissionActive).thenReturn(paymentSubmissionActive)
        whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(1_000))
        whenever(db.transferDao()).thenReturn(transferDao)
        whenever(db.configDao()).thenReturn(mock())
        whenever(db.configDao().getAll()).thenReturn(MutableStateFlow(listOf(to.bitkit.data.entities.ConfigEntity())))
        whenever(pubkyRepo.publicKey).thenReturn(MutableStateFlow(null))
        whenever(onchainSendAttemptStore.backupStateVersion).thenReturn(MutableStateFlow(0L))
        whenever(onchainSendAttemptStore.backupSnapshot(eq(0), any())).doSuspendableAnswer {
            val capture = it.getArgument<suspend () -> List<to.bitkit.models.PaykitPaymentStateBackup.Proof>>(1)
            onchainSendAttemptStore.backupSnapshot(0) to capture()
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
        whenever { transferDao.getAll() }.thenReturn(emptyList())
        whenever { privatePaykitRepo.restoreBackup(anyOrNull()) }.thenReturn(Result.success(Unit))
        whenever { privatePaykitRepo.backupSnapshot() }.thenReturn(Result.success(PrivatePaykitBackupSnapshot(null, 0)))
        whenever(privatePaykitRepo.backupStateVersion).thenReturn(MutableStateFlow(0L))
        whenever(paykitSdkService.backupStateVersion).thenReturn(MutableStateFlow(0L))
        whenever { paykitPaymentProofRepo.backupSnapshot() }.thenReturn(emptyList())
        whenever { paykitUsdtPaymentRepo.backupSnapshot() }.thenReturn(
            PaykitUsdtStateBackup(emptyList(), emptyList())
        )
        whenever(usdtRepo.state).thenReturn(MutableStateFlow(UsdtWalletState()))
        whenever(paykitUsdtPaymentRepo.backupStateVersion).thenReturn(MutableStateFlow(0L))
        whenever(paykitPresentationStore.backupSnapshot()).thenReturn(emptyMap())
        whenever(paykitAllowanceStore.backupSnapshot()).thenReturn(emptyMap())
        whenever { paykitOutboundDeliveryStore.backupSnapshot() }.thenReturn(emptyMap())
        whenever(privatePaykitAddressReservationRepo.preparePublicAddressRestore()).thenReturn(false)
        whenever { privatePaykitAddressReservationRepo.restoreBackup(anyOrNull(), any()) }
            .thenReturn(Result.success(Unit))
        whenever { privatePaykitAddressReservationRepo.quarantinedPublicAddressesSnapshot() }.thenReturn(emptySet())
        whenever { privatePaykitAddressReservationRepo.restoredCeilings() }.thenReturn(emptyMap())
        whenever { privatePaykitAddressReservationRepo.backupSnapshot() }.thenReturn(Result.success(null))
        whenever(privatePaykitAddressReservationRepo.backupStateVersion).thenReturn(MutableStateFlow(0L))
        whenever {
            privatePaykitAddressReservationRepo.reconcileReservedIndexesWithLdk()
        }.thenReturn(Result.success(Unit))

        whenever { vssBackupClient.listKeys() }.thenReturn(Result.success(emptyList()))
        whenever(pubkyRepo.hasIdentityForBackup()).thenReturn(false)
        whenever(pubkyRepo.isIdentityRestorationSettled()).thenAnswer { identityRestorationSettled }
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
    fun `profile backup retry admission does not retry unrelated storage failures`() {
        assertFalse(PaykitException.Storage("wallet_wipe_in_progress", "wipe").isTemporaryBackupFailure())
        assertFalse(AppError(PaykitException.Storage("wallet_wipe_in_progress", "wipe")).isTemporaryBackupFailure())
        assertFalse(PaykitException.Storage("unknown", "profile_removal_in_progress").isTemporaryBackupFailure())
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
        assertFailedMarkSurvivesWipe(isObserving = true)
    }

    @Test
    fun `stopped wallet retries a failed mark before another wipe`() = test {
        assertFailedMarkSurvivesWipe(isObserving = false)
    }

    private suspend fun TestScope.assertFailedMarkSurvivesWipe(isObserving: Boolean) {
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
        val refused = BackupRepoTestError("refused before local deletion")
        whenever { onchainWallet.wipe(any()) }.thenAnswer { throw refused }
        val wipe = createWipeUseCase()
        try {
            settingsData.update { it.copy(selectedCurrency = "EUR") }
            runCurrent()
            if (!isObserving) {
                sut.stopObservingBackups()
                runCurrent()
            }
            val result = wipe(resetWalletState = { error("must retain wallet") }, onSuccess = {})
            assertIs<BackupStatusWritePending>(result.exceptionOrNull())
            verify(onchainWallet, never()).wipe(any())
            verify(keychain, never()).wipe(any())
            verify(settingsStore, never()).reset()
            runCurrent()
            failRequiredWrite = false
            if (isObserving) {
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
                assertEquals(WipeStep.ONCHAIN_WALLET, failure.step)
                assertSame(refused, failure.cause)
                assertTrue(statuses.value.getValue(category).isRequired)
                verify(onchainWallet).wipe(any())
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
        val sharing = mock<ContactPaymentSettingsRepo>()
        whenever { sharing.withWalletWipe<Unit>(any(), any()) }.doSuspendableAnswer {
            it.getArgument<suspend (suspend () -> Unit) -> Unit>(0)(it.getArgument(1))
        }
        whenever { privatePaykitRepo.withProfileDeletionPaused<Unit>(any()) }.doSuspendableAnswer {
            it.getArgument<suspend (PrivatePaykitRepo.ProfileDeletionPause) -> Unit>(0)
                .invoke(PrivatePaykitRepo.ProfileDeletionPause())
        }
        whenever { privatePaykitRepo.finishProfileRemoval(any()) }.thenReturn(Result.success(Unit))
        whenever { pubkyRepo.withWalletWipeAdmission<Unit>(any()) }.doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(0).invoke()
        }
        return createWipeUseCase(sharing)
    }

    private fun createWipeUseCase(sharing: ContactPaymentSettingsRepo) = WipeWalletUseCase(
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
        pubkySwapsRouteRepo = mock(),
        privatePaykitRepo = Provider { privatePaykitRepo },
        privatePaykitAddressReservationRepo = privatePaykitAddressReservationRepo,
        firebaseMessaging = mock(),
        firebaseInstallations = mock(),
        migrationService = mock(),
        paykitSdkService = PaykitSdkService(mock(), keychain, mock(), settingsStore = mock()) { mock() },
        usdtRepo = usdtRepo,
        paykitUsdtPaymentRepo = paykitUsdtPaymentRepo,
        paykitReceiptRepo = mock(),
        profileRemovalStore = ProfileRemovalStore.inMemoryForTesting(),
        contactPaymentSettingsRepo = Provider { sharing },
        connectionRecovery = connectionRecoveryFixture(settingsStore, keychain, vssClients),
        wakeRepo = mock(),
        watchLinkRepo = Provider { mock() },
        onchainWallet = onchainWallet,
        ldkIndexReader = mock(),
        onchainStarter = mock(),
    )

    @Test
    fun `cancelled wipe drain resumes automatic backups for the retained wallet`() = test {
        val category = BackupCategory.SETTINGS
        val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(required = 1_000, synced = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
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
            verify(onchainWallet, never()).wipe(any())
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
    fun `metadata backup preserves complete data when contact overrides cannot be read`() = test {
        stubMetadataBackupReads()
        val error = AppError("store unavailable")
        whenever(pubkyRepo.snapshotContactProfileOverrides()).thenReturn(Result.failure(error))
        val failure = assertIs<BackupIdentityUnavailable>(sut.triggerBackup(BackupCategory.METADATA).exceptionOrNull())
        assertEquals(error.message, failure.cause?.message)
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.METADATA.name), any())

        stubMetadataBackupReads()
        sut.triggerBackup(BackupCategory.METADATA).getOrThrow()
        verify(vssBackupClient).putObject(eq(BackupCategory.METADATA.name), any())
    }

    @Test
    fun `wallet backup preserves complete data while stored identity is unresolved`() = test {
        whenever(pubkyRepo.hasIdentityForBackup()).thenReturn(true)
        assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())

        whenever(privatePaykitRepo.backupSnapshot()).thenReturn(
            Result.success(PrivatePaykitBackupSnapshot("fresh-sdk-state", 0)),
        )
        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()
        val payload = argumentCaptor<ByteArray>()
        verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), payload.capture())
        val backup = json.decodeFromString<WalletBackupV1>(payload.firstValue.decodeToString())
        assertEquals("fresh-sdk-state", backup.paykitSdkBackupState)
    }

    @Test
    fun `wallet backup keeps the stored paykit state once the stored identity cannot sign in`() = test {
        whenever(pubkyRepo.hasIdentityForBackup()).thenReturn(true)
        identityRestorationSettled = true
        val stored = WalletBackupV1(createdAt = 1, transfers = emptyList(), paykitSdkBackupState = "stored-sdk-state")
        whenever(vssBackupClient.getObject(BackupCategory.WALLET.name)).thenReturn(
            Result.success(
                VssItem(
                    key = BackupCategory.WALLET.name,
                    value = json.encodeToString(stored).toByteArray(),
                    version = 1,
                ),
            ),
        )
        whenever(privatePaykitRepo.backupSnapshot()).thenReturn(
            Result.failure(PaykitException.Identity("invalid_session", "restore")),
        )

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        val payload = argumentCaptor<ByteArray>()
        verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), payload.capture())
        val backup = json.decodeFromString<WalletBackupV1>(payload.firstValue.decodeToString())
        assertEquals("stored-sdk-state", backup.paykitSdkBackupState)
    }

    @Test
    fun `wallet backup waits while the stored identity is still signing in`() = test {
        whenever(pubkyRepo.hasIdentityForBackup()).thenReturn(true)
        whenever(privatePaykitRepo.backupSnapshot()).thenReturn(
            Result.failure(PaykitException.Identity("invalid_session", "restore")),
        )

        assertIs<BackupIdentityUnavailable>(sut.triggerBackup(BackupCategory.WALLET).exceptionOrNull())

        verify(vssBackupClient, never()).getObject(BackupCategory.WALLET.name)
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())

        identityRestorationSettled = true
        advanceTimeBy(15_000)
        runCurrent()

        verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), any())
    }

    @Test
    fun `wallet backup keeps no paykit state when none is stored and the identity cannot sign in`() = test {
        whenever(pubkyRepo.hasIdentityForBackup()).thenReturn(true)
        identityRestorationSettled = true

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        val payload = argumentCaptor<ByteArray>()
        verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), payload.capture())
        assertNull(json.decodeFromString<WalletBackupV1>(payload.firstValue.decodeToString()).paykitSdkBackupState)
    }

    @Test
    fun `wallet backup retries an unreadable identity until it reads again`() = test {
        var readable = false
        whenever(pubkyRepo.hasIdentityForBackup()).doSuspendableAnswer {
            check(readable) { "keychain unavailable" }
            false
        }
        assertIs<BackupIdentityUnavailable>(sut.triggerBackup(BackupCategory.WALLET).exceptionOrNull())
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())

        readable = true
        advanceTimeBy(15_000)
        runCurrent()

        verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), any())
    }

    @Test
    fun `wallet backup with sdk state skips the identity read`() = test {
        whenever(privatePaykitRepo.backupSnapshot()).thenReturn(
            Result.success(PrivatePaykitBackupSnapshot("sdk-state", 0)),
        )
        whenever(pubkyRepo.hasIdentityForBackup()).doSuspendableAnswer { error("keychain unavailable") }

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        verify(pubkyRepo, never()).hasIdentityForBackup()
        verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), any())
    }

    @Test
    fun `blocktank orders are never uploaded`() = test {
        assertFalse(BackupCategory.BLOCKTANK.isUploaded)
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
    fun `a failed spark exit restore is reported as an incomplete restore`() = test {
        whenever(vssBackupClient.getObject(BackupCategory.SPARK_EXIT.name))
            .thenReturn(Result.failure(AppError("unreachable")))

        val failed = sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertTrue(BackupCategory.SPARK_EXIT in failed)
    }

    @Test
    fun `wallet backup waits for submission and includes the latest pending state`() = test {
        val statuses = MutableStateFlow(
            mapOf(BackupCategory.WALLET to BackupItemStatus(required = 1_000)),
        )
        val allowClear = CompletableDeferred(Unit)
        stubBackupStatuses(statuses, allowClear) {}
        stubBackupObservers()
        val proofVersion = MutableStateFlow(0L)
        whenever(paykitPaymentProofStore.backupStateVersion).thenReturn(proofVersion)
        paymentSubmissionActive.value = true
        try {
            sut.startObservingBackups()
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            proofVersion.value++
            runCurrent()
            proofVersion.value++
            runCurrent()

            assertTrue(statuses.value.getValue(BackupCategory.WALLET).isRequired)
            assertTrue(statuses.value.getValue(BackupCategory.WALLET).running)
            verify(privatePaykitRepo, never()).backupSnapshot()
            verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())

            whenever(privatePaykitRepo.backupSnapshot()).thenReturn(
                Result.success(PrivatePaykitBackupSnapshot("pending-write", 0)),
            )
            paymentSubmissionActive.value = false
            runCurrent()

            val payload = argumentCaptor<ByteArray>()
            verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), payload.capture())
            assertEquals(
                "pending-write",
                json.decodeFromString<WalletBackupV1>(String(payload.firstValue)).paykitSdkBackupState,
            )
            verify(paykitPaymentProofRepo).backupSnapshot()
            verify(privatePaykitRepo).backupSnapshot()
        } finally {
            sut.stopObservingBackups()
        }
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
    fun `cancelled manual wallet backup retains pending state and resumes automatically`() = test {
        val statuses = MutableStateFlow(
            mapOf(BackupCategory.WALLET to BackupItemStatus(required = 1_000)),
        )
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        paymentSubmissionActive.value = true
        whenever(privatePaykitRepo.backupSnapshot()).doSuspendableAnswer {
            paymentSubmissionActive.first { !it }
            Result.success(PrivatePaykitBackupSnapshot("pending-write", 0))
        }

        val backup = launch { sut.triggerBackup(BackupCategory.WALLET) }
        runCurrent()
        verify(privatePaykitRepo).backupSnapshot()
        assertTrue(statuses.value.getValue(BackupCategory.WALLET).running)

        backup.cancelAndJoin()

        assertTrue(backup.isCancelled)
        assertFalse(statuses.value.getValue(BackupCategory.WALLET).running)
        assertTrue(statuses.value.getValue(BackupCategory.WALLET).isRequired)
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())

        try {
            sut.startObservingBackups()
            paymentSubmissionActive.value = false
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()

            val payload = argumentCaptor<ByteArray>()
            verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), payload.capture())
            assertEquals(
                "pending-write",
                json.decodeFromString<WalletBackupV1>(String(payload.firstValue)).paykitSdkBackupState,
            )
            assertFalse(statuses.value.getValue(BackupCategory.WALLET).running)
            assertFalse(statuses.value.getValue(BackupCategory.WALLET).isRequired)
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `restored accepted Blocktank funding finishes through the ordinary follow-up`() = test {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/candidate-fee-rates-golden.json")).readBytes()
        val state = requireNotNull(json.decodeFromString<WalletBackupV1>(bytes.decodeToString()).paykitPaymentState)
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
        val wire = to.bitkit.models.ActiveOnchainAttemptBackup.from(funding, "regtest", originalWire.wallet.binding)
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn(originalWire.wallet.binding)
        whenever(onchainSendAttemptStore.current()).thenReturn(funding)
        stubWalletBackup(paykitPaymentState = state.copy(pendingProofs = emptyList(), activeOnchainAttempt = wire))
        sut.performFullRestoreFromLatestBackup().getOrThrow()
        val ordered = org.mockito.kotlin.inOrder(onchainSendAttemptStore, transferDao, privatePaykitRepo, lightningRepo)
        ordered.verify(onchainSendAttemptStore).restoreActive(
            wire.restored("regtest", wire.wallet.binding, WalletScope.default, 0)
        )
        ordered.verify(transferDao).upsert(any<List<TransferEntity>>())
        ordered.verify(privatePaykitRepo).restoreBackup(anyOrNull())
        ordered.verify(lightningRepo).completeAcceptedOrdinaryFollowup(requireNotNull(funding.txid))
        whenever(onchainSendAttemptStore.current()).thenReturn(funding.copy(evidence = OnchainSendEvidence.Unknown))
        stubWalletBackup(
            paykitPaymentState = state.copy(
                pendingProofs = emptyList(),
                activeOnchainAttempt = wire.copy(status = "unknown")
            )
        )
        sut.performFullRestoreFromLatestBackup().getOrThrow()
        verify(lightningRepo, times(1)).completeAcceptedOrdinaryFollowup(any())
    }

    @Test
    fun `restored accepted ordinary payment resumes after original context without another node event`() = test {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/candidate-fee-rates-golden.json")).readBytes()
        val state = requireNotNull(json.decodeFromString<WalletBackupV1>(bytes.decodeToString()).paykitPaymentState)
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
        val wire = to.bitkit.models.ActiveOnchainAttemptBackup.from(ordinary, "regtest", originalWire.wallet.binding)
        whenever(onchainSendAttemptStore.current()).thenReturn(ordinary)
        val restoringWhenFollowed = mutableListOf<Boolean>()
        whenever(lightningRepo.completeAcceptedOrdinaryFollowup(any())).thenAnswer {
            restoringWhenFollowed += sut.isRestoreInProgress()
            Unit
        }
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn(originalWire.wallet.binding)
        stubWalletBackup(paykitPaymentState = state.copy(pendingProofs = emptyList(), activeOnchainAttempt = wire))
        sut.performFullRestoreFromLatestBackup().getOrThrow()
        val ordered = inOrder(onchainSendAttemptStore, privatePaykitRepo, onchainStarter, lightningRepo)
        ordered.verify(
            onchainSendAttemptStore
        ).restoreActive(wire.restored("regtest", wire.wallet.binding, WalletScope.default, 0))
        ordered.verify(privatePaykitRepo).restoreBackup(anyOrNull())
        ordered.verify(onchainStarter).ensureOpen(0)
        ordered.verify(lightningRepo).completeAcceptedOrdinaryFollowup(requireNotNull(ordinary.txid))

        // An announced restore ends after the call, and the on-chain wallet opens only then
        sut.setRestorePending(true)
        sut.performFullRestoreFromLatestBackup().getOrThrow()
        assertEquals(1, restoringWhenFollowed.size)
        sut.setRestorePending(false)
        assertEquals(listOf(false, false), restoringWhenFollowed)
        whenever(onchainSendAttemptStore.current()).thenReturn(ordinary.copy(evidence = OnchainSendEvidence.Unknown))
        stubWalletBackup(
            paykitPaymentState = state.copy(
                pendingProofs = emptyList(),
                activeOnchainAttempt = wire.copy(status = "unknown")
            )
        )
        sut.performFullRestoreFromLatestBackup().getOrThrow()
        verify(lightningRepo, times(2)).completeAcceptedOrdinaryFollowup(any())
    }

    @Test
    fun `older unresolved backup resumes accepted merged ordinary guard`() = test {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/candidate-fee-rates-golden.json")).readBytes()
        val state = requireNotNull(json.decodeFromString<WalletBackupV1>(bytes.decodeToString()).paykitPaymentState)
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

        val ordered = org.mockito.kotlin.inOrder(onchainSendAttemptStore, privatePaykitRepo, lightningRepo)
        ordered.verify(onchainSendAttemptStore).restoreActive(downloaded)
        ordered.verify(privatePaykitRepo).restoreBackup(anyOrNull())
        ordered.verify(lightningRepo).completeAcceptedOrdinaryFollowup(requireNotNull(merged.txid))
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
            val capture = it.getArgument<suspend () -> List<PaykitPaymentStateBackup.Proof>>(1)
            null to capture()
        }
        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()
        val data = argumentCaptor<ByteArray>()
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.WALLET.name), data.capture()) }
        val payload = json.decodeFromString<WalletBackupV1>(data.firstValue.decodeToString())
        assertEquals(listOf(transfer), payload.transfers)
    }

    @Test
    fun `wallet backup keeps both devices' transfers and allowance spends`() = test {
        val identity = "pubky" + "z".repeat(52)
        val mine = TransferEntity(
            id = "mine",
            type = TransferType.TO_SPENDING,
            amountSats = 1000,
            createdAt = 1,
        )
        val theirs = mine.copy(id = "theirs")
        val mySpend = PaykitAllowanceStateBackup.AutomaticSpend(
            attemptId = "attempt-mine",
            counterparty = "pubky" + "y".repeat(52),
            allowanceId = "allowance-1",
            amountSats = 1_000uL,
            admittedAt = "2026-10-27T01:00:00.000Z",
        )
        val theirSpend = mySpend.copy(attemptId = "attempt-theirs")
        val myAllowances = PaykitAllowanceStateBackup(automaticSpends = listOf(mySpend)).restored()
        whenever(transferDao.getAll()).thenReturn(listOf(mine))
        whenever(paykitAllowanceStore.backupSnapshot()).thenReturn(mapOf(identity to myAllowances))
        whenever(paykitAllowanceExecutor.localState(identity)).thenReturn(myAllowances)
        whenever(paykitAllowanceExecutor.updateLocalStateDurably(eq(identity), any())).doSuspendableAnswer {
            it.getArgument<(PaykitAllowanceLocalState) -> PaykitAllowanceLocalState>(1)(myAllowances)
        }
        // What the client's rules return: transfers by id and spends by attempt id from both devices.
        val merged = walletCopy(
            transfers = listOf(mine, theirs),
            allowances = mapOf(identity to PaykitAllowanceStateBackup(automaticSpends = listOf(mySpend, theirSpend))),
        )
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenReturn(merged)
        storeWalletCopy(walletCopy(transfers = listOf(theirs)))

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        verifyBlocking(transferDao) { upsert(listOf(theirs)) }
        val change = argumentCaptor<(PaykitAllowanceLocalState) -> PaykitAllowanceLocalState>()
        verifyBlocking(paykitAllowanceExecutor) { updateLocalStateDurably(eq(identity), change.capture()) }
        assertEquals(
            listOf("attempt-mine", "attempt-theirs"),
            change.firstValue(myAllowances).automaticSpends.map { it.attemptId },
        )
        val data = argumentCaptor<ByteArray>()
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.WALLET.name), data.capture()) }
        assertEquals(json.parseToJsonElement(String(merged)), json.parseToJsonElement(String(data.firstValue)))
    }

    @Test
    fun `a wallet write that skips the merge still carries the other device's allowance history`() = test {
        val identity = "pubky" + "z".repeat(52)
        val keychainValues = mutableMapOf<String, String>()
        whenever(keychain.loadString(any())).thenAnswer { keychainValues[it.getArgument<String>(0)] }
        whenever(keychain.upsertString(any(), any())).doSuspendableAnswer {
            keychainValues[it.getArgument(0)] = it.getArgument(1)
        }
        val payment = PaykitAllowanceStateBackup.JournalEntry(
            attemptId = "attempt-theirs",
            isAutomatic = true,
            requestId = PaykitPaymentRequestId("request-1", "pubky" + "y".repeat(52)),
            allowanceId = "allowance-1",
            amountSats = 12uL,
            paymentEndpointIdentifier = "btc-lightning-bolt11",
            stage = "succeeded",
            createdAt = "2026-10-27T01:00:00.000Z",
        )
        whenever(paykitAllowanceExecutor.localState(identity)).thenReturn(PaykitAllowanceLocalState())
        // The other device's copy, as the client's rules return it while this device has no history of its own.
        val theirs = walletCopy(
            transfers = emptyList(),
            allowances = mapOf(identity to PaykitAllowanceStateBackup(journal = listOf(payment))),
        )
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenReturn(theirs)
        storeWalletCopy(theirs)
        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        // The next write finds the stored copy seen: no merge, and this device's own copy has no history.
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenAnswer {
            it.getArgument<ByteArray>(1)
        }
        whenever { vssBackupClient.putMerged(eq(BackupCategory.WALLET.name), any(), any(), any()) }
            .doSuspendableAnswer {
                val value = it.getArgument<suspend () -> ByteArray>(3)()
                vssBackupClient.putObject(
                    BackupCategory.WALLET.name,
                    value
                ).map { item -> MergedCopy.of(value, item.version) }
            }
        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        val data = argumentCaptor<ByteArray>()
        verifyBlocking(vssBackupClient, times(2)) { putObject(eq(BackupCategory.WALLET.name), data.capture()) }
        val written = json.decodeFromString<WalletBackupV1>(String(data.secondValue))
        assertEquals(listOf(payment), written.paykitPaymentState?.allowances?.get(identity)?.journal)
        assertEquals(
            setOf(payment.requestId),
            written.paykitPaymentState?.allowances?.get(identity)?.autoPaidRequestIds
        )
    }

    @Test
    fun `wallet merge changes no held transfer and settles those of channels once the other ones are in`() = test {
        val pending = TransferEntity(
            id = "t1",
            type = TransferType.TO_SPENDING,
            amountSats = 1000,
            channelId = "mine",
            createdAt = 1,
        )
        val exit = pending.copy(id = "exit", type = TransferType.SPARK_EXIT)
        val added = pending.copy(id = "t2", type = TransferType.FORCE_CLOSE)
        whenever(transferDao.getAll()).thenReturn(listOf(pending, exit))
        // What the client's rules return: the settled copy of each transfer wins over a pending one
        val merged = walletCopy(
            transfers = listOf(pending.copy(isSettled = true), exit.copy(isSettled = true), added),
        )
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenReturn(merged)
        storeWalletCopy(walletCopy(transfers = listOf(pending, added)))

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        // This device's running exit settles by its own record
        verifyBlocking(transferDao, never()) { markSettled(any(), any()) }
        val ordered = org.mockito.kotlin.inOrder(transferDao, transferRepo)
        ordered.verifyBlocking(transferDao) { upsert(listOf(added)) }
        ordered.verifyBlocking(transferRepo) { settleChannelTransfers() }
    }

    @Test
    fun `a restore settles the transfers of channels once the orders and activities are back`() = test {
        sut.performFullRestoreFromLatestBackup().getOrThrow()

        val ordered = org.mockito.kotlin.inOrder(vssBackupClient, transferRepo)
        ordered.verifyBlocking(vssBackupClient) { getObject(BackupCategory.ACTIVITY.name) }
        ordered.verifyBlocking(transferRepo) { settleChannelTransfers() }
    }

    @Test
    fun `wallet merge never applies the other device's Paykit state, USDT export or payment guards`() = test {
        // A key only the stored copy has is taken by the rules, so the merged copy carries the other device's state.
        val merged = json.encodeToString(
            WalletBackupV1(
                createdAt = 1,
                transfers = emptyList(),
                paykitSdkBackupState = "their-paykit-state",
                usdtWallet = "their-usdt-export",
                paykitPaymentState = PaykitPaymentStateBackup(
                    subscriptions = mapOf(
                        "subscription" to PaykitPaymentStateBackup.Subscription(emptyList(), emptySet()),
                    ),
                    pendingProofs = emptyList(),
                    usdt = PaykitUsdtStateBackup(emptyList(), emptyList()),
                ),
            )
        ).toByteArray()
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenReturn(merged)
        storeWalletCopy(merged)

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        verifyBlocking(privatePaykitRepo, never()) { restoreBackup(anyOrNull()) }
        verifyBlocking(usdtRepo, never()) { restoreBackup(any()) }
        verifyBlocking(paykitUsdtPaymentRepo, never()) { restoreBackup(any()) }
        verifyBlocking(onchainSendAttemptStore, never()) { restoreActive(any()) }
        verifyBlocking(paykitPaymentProofRepo, never()) { restoreBackup(any()) }
        verifyBlocking(paykitPresentationStore, never()) { restoreBackup(any()) }
        verifyBlocking(paykitAllowanceStore, never()) { restoreBackup(any()) }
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
    fun `wallet merge raises reservations, account indexes and sent receipts, and replaces the receive address`() =
        test {
            val identity = "pubky" + "z".repeat(52)
            whenever { privatePaykitAddressReservationRepo.mergeBackup(any(), any()) }.thenReturn(Result.success(true))
            whenever { walletRepo.replaceReusableReceiveAddress() }.thenReturn(Result.success(Unit))
            val merged = """{"privatePaykitHighestReservedReceiveIndexByAddressType": {"nativeSegwit": 9},
                "publicPaykitLegacyAddresses": ["old"],
                "watchOnlyAccountAllocationState": {"highestAccountIndexByWallet": {"0": 4}},
                "paykitPaymentState": {"sentReceipts": {"$identity": ["r1"]}}}""".toByteArray()
            whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenReturn(merged)
            storeWalletCopy(merged)

            sut.triggerBackup(BackupCategory.WALLET).getOrThrow()
            runCurrent()

            verifyBlocking(privatePaykitAddressReservationRepo) {
                mergeBackup(mapOf("nativeSegwit" to 9), setOf("old"))
            }
            verifyBlocking(privatePaykitAddressReservationRepo) { reconcileReservedIndexesWithLdk() }
            // Backup status writes go through the cache too; exactly one write clears the receive address.
            verifyBlocking(cacheStore) { update(argThat { clearsReceiveAddress() }) }
            verifyBlocking(walletRepo) { replaceReusableReceiveAddress() }
            verifyBlocking(watchOnlyAccountStore) { raiseHighestAccountIndexes(mapOf("0" to 4)) }
            verifyBlocking(paykitOutboundDeliveryStore) { restoreBackup(mapOf(identity to setOf("r1"))) }
        }

    @Test
    fun `wallet upload keeps this device's own sdk state, on-chain send and proofs over the stored copy's`() = test {
        // The other device's copy still carries this device's ended send and its proof, and a signed-out profile's
        // state.
        val ended = """{"requestId": "r1", "payerIdentity": "me"}"""
        val stored = """{"createdAt": 1, "transfers": [], "paykitSdkBackupState": "their-sdk",
            "paykitPaymentState": {"subscriptions": {}, "activeOnchainAttempt": $ended,
                "pendingProofs": [{"requestId": "r1", "identity": "me"}]}}""".toByteArray()
        // What the client's rules return: a key this device has as null or none is taken from the stored copy.
        val merged = """{"createdAt": 2, "transfers": [], "usdtWallet": "their-usdt",
            "paykitSdkBackupState": "their-sdk",
            "paykitPaymentState": {"subscriptions": {}, "activeOnchainAttempt": $ended,
                "pendingProofs": [{"requestId": "r1", "identity": "me"}]}}""".toByteArray()
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), eq(stored))).thenReturn(merged)
        storeWalletCopy(stored)

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        val data = argumentCaptor<ByteArray>()
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.WALLET.name), data.capture()) }
        val upload = json.parseToJsonElement(String(data.firstValue)).jsonObject
        val payments = upload.getValue("paykitPaymentState").jsonObject
        assertEquals(JsonNull, upload["paykitSdkBackupState"])
        assertEquals(JsonNull, payments["activeOnchainAttempt"])
        assertEquals(JsonArray(emptyList()), payments["pendingProofs"])
        assertEquals("their-usdt", upload["usdtWallet"]?.jsonPrimitive?.content)
    }

    @Test
    fun `wallet merge replaces the cleared receive address when nothing was raised here`() = test {
        whenever { privatePaykitAddressReservationRepo.mergeBackup(any(), any()) }.thenReturn(Result.success(false))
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

    @Test
    fun `wallet merge retires the shown receive address the other device reserved below this device's own`() = test {
        val reservationData = MutableStateFlow(PrivatePaykitReservationData())
        val reservationStore = mock<PrivatePaykitReservationStore>()
        whenever(reservationStore.data).thenReturn(reservationData)
        whenever { reservationStore.update(any()) }.thenAnswer {
            reservationData.update(it.getArgument<(PrivatePaykitReservationData) -> PrivatePaykitReservationData>(0))
        }
        val reservations = PrivatePaykitAddressReservationRepo(
            testDispatcher,
            reservationStore,
            settingsStore,
            coreService,
            lightningRepo,
            cacheStore,
            keychain,
        )
        whenever { lightningRepo.revealReceiveAddresses(any(), any()) }.thenReturn(Result.success(Unit))
        whenever { lightningRepo.newAddressInfoForType(any(), any()) }.thenReturn(
            Result.success(OnchainAddress("address12", 12u, OnchainKeychain.RECEIVE)),
            Result.success(OnchainAddress("address13", 13u, OnchainKeychain.RECEIVE)),
        )
        whenever { walletRepo.replaceReusableReceiveAddress() }.thenReturn(Result.success(Unit))
        // Receive shows index 12 here, then a contact takes index 13.
        assertEquals("address12", reservations.nextReusableReceiveAddress().getOrThrow())
        val contact = "pubky" + "z".repeat(52)
        assertEquals("address13", reservations.currentOrRotatedAddress(contact).getOrThrow())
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
        whenever { privatePaykitAddressReservationRepo.mergeBackup(any(), any()) }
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
        whenever { privatePaykitAddressReservationRepo.mergeBackup(any(), any()) }.thenReturn(Result.success(true))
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
    fun `wallet merge applies an allowance entry's readable checks when another is garbled`() = test {
        val identity = "pubky" + "z".repeat(52)
        val mine = PaykitAllowanceLocalState()
        whenever(paykitAllowanceExecutor.localState(any())).thenReturn(mine)
        whenever(paykitAllowanceExecutor.updateLocalStateDurably(any(), any())).doSuspendableAnswer {
            it.getArgument<(PaykitAllowanceLocalState) -> PaykitAllowanceLocalState>(1)(mine)
        }
        val merged = """{"paykitPaymentState": {"allowances": {
            "$identity": {"ledgerRevisionFloor": 4, "endedAllowanceIds": "garbled", "automaticSpends": null}}}}"""
            .toByteArray()
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenReturn(merged)
        storeWalletCopy(merged)

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        val change = argumentCaptor<(PaykitAllowanceLocalState) -> PaykitAllowanceLocalState>()
        verifyBlocking(paykitAllowanceExecutor) { updateLocalStateDurably(eq(identity), change.capture()) }
        assertEquals(mine.copy(ledgerRevisionFloor = 4uL), change.firstValue(mine))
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
        val other = "pubky" + "x".repeat(52)
        val theirs = TransferEntity(
            id = "theirs",
            type = TransferType.TO_SPENDING,
            amountSats = 1000,
            createdAt = 1,
        )
        val spend = PaykitAllowanceStateBackup.AutomaticSpend(
            attemptId = "attempt-theirs",
            counterparty = "pubky" + "y".repeat(52),
            allowanceId = "allowance-1",
            amountSats = 1_000uL,
            admittedAt = "2026-10-27T01:00:00.000Z",
        )
        val mine = PaykitAllowanceLocalState()
        whenever(paykitAllowanceExecutor.localState(any())).thenReturn(mine)
        whenever(paykitAllowanceExecutor.updateLocalStateDurably(any(), any())).doSuspendableAnswer {
            it.getArgument<(PaykitAllowanceLocalState) -> PaykitAllowanceLocalState>(1)(mine)
        }
        // A newer build's transfer and allowance layouts sit next to entries this build reads.
        val merged = """{"transfers": [{"id": "newer", "type": "SOMETHING_NEW"}, ${json.encodeToString(theirs)}],
            "paykitPaymentState": {"allowances": {
                "$identity": {"groups": [{"newerLayout": true}], "ledgerRevisionFloor": 3,
                    "automaticSpends": [{"attemptId": "half"}, ${json.encodeToString(spend)}]},
                "$other": {"ledgerRevisionFloor": "not a number"}}}}""".toByteArray()
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenReturn(merged)
        storeWalletCopy(merged)

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        verifyBlocking(transferDao) { upsert(listOf(theirs)) }
        val change = argumentCaptor<(PaykitAllowanceLocalState) -> PaykitAllowanceLocalState>()
        verifyBlocking(paykitAllowanceExecutor) { updateLocalStateDurably(eq(identity), change.capture()) }
        val applied = change.firstValue(mine)
        assertEquals(3uL, applied.ledgerRevisionFloor)
        assertEquals(listOf("attempt-theirs"), applied.automaticSpends.map { it.attemptId })
        verifyBlocking(paykitAllowanceExecutor, never()) { updateLocalStateDurably(eq(other), any()) }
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
        whenever(paykitAllowanceStore.backupSnapshot()).thenThrow(SerializationException("unreadable state"))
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
    fun `wallet backup rejects private consumption changed during proof capture`() = test {
        val version = MutableStateFlow(0L)
        whenever(privatePaykitRepo.backupStateVersion).thenReturn(version)
        whenever { onchainSendAttemptStore.backupSnapshot(any(), any()) }.doSuspendableAnswer {
            version.update { current -> current + 1 }
            val capture = it.getArgument<suspend () -> List<PaykitPaymentStateBackup.Proof>>(1)
            null to capture()
        }
        assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)
        verify(privatePaykitRepo, times(3)).backupSnapshot()
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())
    }

    @Test
    fun `wallet backup recaptures after private state changes without uploading the discarded snapshot`() = test {
        val version = MutableStateFlow(0L)
        whenever(privatePaykitRepo.backupStateVersion).thenReturn(version)
        whenever(privatePaykitRepo.backupSnapshot()).doSuspendableAnswer {
            Result.success(PrivatePaykitBackupSnapshot("private-state-${version.value}", 0))
        }
        var captures = 0
        whenever(onchainSendAttemptStore.backupSnapshot(eq(0), any())).doSuspendableAnswer {
            captures++
            if (captures == 1) version.update { current -> current + 1 }
            val capture = it.getArgument<suspend () -> List<PaykitPaymentStateBackup.Proof>>(1)
            null to capture()
        }

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        assertEquals(2, captures)
        val payload = argumentCaptor<ByteArray>()
        verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), payload.capture())
        val backup = json.decodeFromString<WalletBackupV1>(payload.firstValue.decodeToString())
        assertEquals("private-state-1", backup.paykitSdkBackupState)
    }

    @Test
    fun `wallet backup accepts SDK changes included in its queued export`() = test {
        val sdkVersion = MutableStateFlow(0L)
        whenever(paykitSdkService.backupStateVersion).thenReturn(sdkVersion)
        whenever(privatePaykitRepo.backupSnapshot()).doSuspendableAnswer {
            sdkVersion.update { current -> current + 1 }
            Result.success(PrivatePaykitBackupSnapshot("latest-sdk-state", sdkVersion.value))
        }

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        val payload = argumentCaptor<ByteArray>()
        verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), payload.capture())
        val backup = json.decodeFromString<WalletBackupV1>(payload.firstValue.decodeToString())
        assertEquals("latest-sdk-state", backup.paykitSdkBackupState)
        verify(privatePaykitRepo).backupSnapshot()
    }

    @Test
    fun `wallet backup checks SDK and reservation changes through the last capture`() = test {
        val sdkVersion = MutableStateFlow(0L)
        val reservationVersion = MutableStateFlow(0L)
        whenever(paykitSdkService.backupStateVersion).thenReturn(sdkVersion)
        whenever(privatePaykitAddressReservationRepo.backupStateVersion).thenReturn(reservationVersion)
        for (version in listOf(sdkVersion, reservationVersion)) {
            whenever(privatePaykitRepo.backupSnapshot()).doSuspendableAnswer {
                Result.success(PrivatePaykitBackupSnapshot("sdk-${sdkVersion.value}", sdkVersion.value))
            }
            whenever(paykitUsdtPaymentRepo.backupSnapshot()).thenAnswer {
                version.update { current -> current + 1 }
                PaykitUsdtStateBackup(emptyList(), emptyList())
            }

            assertTrue(sut.triggerBackup(BackupCategory.WALLET).exceptionOrNull() is WalletBackupSnapshotChanged)
        }
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())
    }

    @Test
    fun `wallet backup rejects identity replacement between snapshot attempts`() = test {
        var generation = 0L
        val version = MutableStateFlow(0L)
        var versionReads = 0
        whenever(paykitSdkService.runtimeGeneration).thenAnswer { generation }
        whenever(privatePaykitRepo.backupStateVersion).thenAnswer {
            // Replace the identity after its final check, as the first snapshot is discarded.
            if (++versionReads == 2) generation++
            version
        }
        whenever(onchainSendAttemptStore.backupSnapshot(eq(0), any())).doSuspendableAnswer {
            version.update { current -> current + 1 }
            val capture = it.getArgument<suspend () -> List<PaykitPaymentStateBackup.Proof>>(1)
            null to capture()
        }

        val error = sut.triggerBackup(BackupCategory.WALLET).exceptionOrNull()

        assertEquals("Paykit identity changed during wallet snapshot", error?.message)
        verify(privatePaykitRepo).backupSnapshot()
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())
    }

    @Test
    fun `wallet backup rejects identity replacement without retrying into the new identity`() = test {
        var generation = 0L
        whenever(paykitSdkService.runtimeGeneration).thenAnswer { generation }
        whenever(privatePaykitRepo.backupSnapshot()).doSuspendableAnswer {
            generation++
            Result.success(PrivatePaykitBackupSnapshot("replacement", 0))
        }

        assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)

        verify(privatePaykitRepo).backupSnapshot()
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())
    }

    @Test
    fun `automatic backup retries exhausted contention after state becomes quiet`() = test {
        val statuses = MutableStateFlow(mapOf(BackupCategory.WALLET to BackupItemStatus(required = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        val version = MutableStateFlow(0L)
        whenever(privatePaykitRepo.backupStateVersion).thenReturn(version)
        var collisions = 3
        whenever(onchainSendAttemptStore.backupSnapshot(eq(0), any())).doSuspendableAnswer {
            if (collisions-- > 0) version.update { current -> current + 1 }
            val capture = it.getArgument<suspend () -> List<PaykitPaymentStateBackup.Proof>>(1)
            null to capture()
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
        whenever(privatePaykitRepo.backupSnapshot()).thenReturn(
            Result.failure(WalletBackupSnapshotChanged()),
            Result.failure(WalletBackupSnapshotChanged()),
            Result.failure(WalletBackupSnapshotChanged()),
            Result.success(PrivatePaykitBackupSnapshot(null, 0)),
        )
        try {
            sut.startObservingBackups()
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            verify(privatePaykitRepo, times(3)).backupSnapshot()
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
    fun `restore brings back each identity's allowance journal and history`() = test {
        val identity = "pubky" + "z".repeat(52)
        val allowances = PaykitAllowanceStateBackup(
            journal = listOf(
                PaykitAllowanceStateBackup.JournalEntry(
                    attemptId = "attempt-1",
                    isAutomatic = true,
                    requestId = PaykitPaymentRequestId("request-1", "pubky" + "y".repeat(52)),
                    allowanceId = "allowance-1",
                    amountSats = 1_000uL,
                    paymentEndpointIdentifier = "btc-lightning-bolt11",
                    paymentHash = "ab".repeat(32),
                    stage = "sent",
                    createdAt = "2026-10-27T01:00:00Z",
                ),
            ),
            autoPaidSatsByAllowance = mapOf("pubky${"y".repeat(52)}/allowance-1" to 3_000uL),
        )
        stubWalletBackup(
            paykitPaymentState = PaykitPaymentStateBackup(
                subscriptions = emptyMap(),
                pendingProofs = emptyList(),
                allowances = mapOf(identity to allowances),
            ),
        )

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        verify(paykitAllowanceStore).restoreBackup(mapOf(identity to allowances.restored()))
    }

    @Test
    fun `wallet restore pauses automatic allowance payments before restoring wallet state`() = test {
        val identity = "pubky" + "z".repeat(52)
        val allowances = PaykitAllowanceStateBackup(ledgerRevisionFloor = 5uL)
        stubWalletBackup(
            paykitSdkBackupState = "saved-sdk-state",
            paykitPaymentState = PaykitPaymentStateBackup(
                subscriptions = emptyMap(),
                pendingProofs = emptyList(),
                allowances = mapOf(identity to allowances),
            ),
        )

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        val order = inOrder(paykitAllowanceStore, privatePaykitRepo)
        order.verify(paykitAllowanceStore).pauseAfterRestore()
        order.verify(paykitAllowanceStore).restoreBackup(mapOf(identity to allowances.restored()))
        order.verify(privatePaykitRepo).restoreBackup("saved-sdk-state")
    }

    @Test
    fun `wallet restore without allowance state still pauses automatic allowance payments`() = test {
        stubWalletBackup(paykitSdkBackupState = "saved-sdk-state")

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        verify(paykitAllowanceStore, never()).restoreBackup(any())
        verify(paykitAllowanceStore).pauseAfterRestore()
    }

    @Test
    fun `restore without Paykit state drops the ledger floor`() = test {
        val identity = "pubky" + "z".repeat(52)
        val allowances = PaykitAllowanceStateBackup(ledgerRevisionFloor = 5uL, endedAllowanceIds = setOf("ended"))
        stubWalletBackup(
            paykitSdkBackupState = null,
            paykitPaymentState = PaykitPaymentStateBackup(
                subscriptions = emptyMap(),
                pendingProofs = emptyList(),
                allowances = mapOf(identity to allowances),
            ),
        )

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        val captor = argumentCaptor<Map<String, PaykitAllowanceLocalState>>()
        verify(paykitAllowanceStore).restoreBackup(captor.capture())
        val restored = captor.firstValue.getValue(identity)
        assertNull(restored.ledgerRevisionFloor)
        assertEquals(setOf("ended"), restored.endedAllowanceIds)
    }

    @Test
    fun `restore with Paykit state keeps the ledger floor`() = test {
        val identity = "pubky" + "z".repeat(52)
        val allowances = PaykitAllowanceStateBackup(ledgerRevisionFloor = 5uL)
        stubWalletBackup(
            paykitSdkBackupState = "saved-sdk-state",
            paykitPaymentState = PaykitPaymentStateBackup(
                subscriptions = emptyMap(),
                pendingProofs = emptyList(),
                allowances = mapOf(identity to allowances),
            ),
        )

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        verify(paykitAllowanceStore).restoreBackup(mapOf(identity to allowances.restored()))
    }

    @Test
    fun `restored accepted Shop reconciles after proof and private state`() = test {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/candidate-fee-rates-golden.json")).readBytes()
        val state = requireNotNull(json.decodeFromString<WalletBackupV1>(bytes.decodeToString()).paykitPaymentState)
        val originalWire = requireNotNull(state.activeOnchainAttempt)
        val wire = originalWire.copy(
            status = "accepted",
            candidateFeeRates = mapOf(requireNotNull(originalWire.txid) to "4")
        )
        whenever(
            onchainSendAttemptStore.current()
        ).thenReturn(wire.restored("regtest", wire.wallet.binding, WalletScope.default, 0))
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn(wire.wallet.binding)
        stubWalletBackup(paykitPaymentState = state.copy(activeOnchainAttempt = wire))
        sut.performFullRestoreFromLatestBackup().getOrThrow()
        val ordered = org.mockito.kotlin.inOrder(paykitPaymentProofRepo, privatePaykitRepo)
        ordered.verify(paykitPaymentProofRepo).restoreBackup(state.pendingProofs)
        ordered.verify(privatePaykitRepo).restoreBackup(anyOrNull())
        ordered.verify(paykitPaymentProofRepo).reconcile()
    }

    @Test
    fun `wallet backup defers the entire never prepared Shop snapshot`() = test {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/candidate-fee-rates-golden.json")).readBytes()
        val state = requireNotNull(json.decodeFromString<WalletBackupV1>(bytes.decodeToString()).paykitPaymentState)
        val wire = requireNotNull(state.activeOnchainAttempt)
        val attempt = wire.restored("regtest", wire.wallet.binding, WalletScope.default, 0).copy(
            evidence = OnchainSendEvidence.Pending,
            txid = null,
            originalInputs = null,
            candidateTxids = emptyList(),
            candidateFeeRates = emptyMap(),
            preparationPending = true,
            restoredFromBackup = false,
        )
        val original = state.pendingProofs.single().copy(paymentIdentifier = null)
        val unrelated = original.copy(paymentAppId = "unrelated-app", identity = "other-payer")
        whenever(onchainSendAttemptStore.backupSnapshot(0)).thenReturn(attempt)
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn(wire.wallet.binding)
        whenever(paykitPaymentProofRepo.backupSnapshot()).thenReturn(listOf(original, unrelated))
        assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())
    }

    @Test
    fun `wallet backup defers unsigned ordinary and transfer snapshots`() = test {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/candidate-fee-rates-golden.json")).readBytes()
        val state = requireNotNull(json.decodeFromString<WalletBackupV1>(bytes.decodeToString()).paykitPaymentState)
        val wire = requireNotNull(state.activeOnchainAttempt)
        val attempt = wire.restored("regtest", wire.wallet.binding, WalletScope.default, 0).copy(
            evidence = OnchainSendEvidence.Pending,
            txid = null,
            originalInputs = null,
            candidateTxids = emptyList(),
            candidateFeeRates = emptyMap(),
            preparationPending = true,
            restoredFromBackup = false,
        )
        val unsigned = attempt.copy(requestId = null, preparationPending = false)
        val original = state.pendingProofs.single().copy(paymentIdentifier = null)
        val unrelated = original.copy(paymentAppId = "unrelated-app", identity = "other-payer")
        whenever(onchainSendAttemptStore.backupSnapshot(0)).thenReturn(unsigned)
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn(wire.wallet.binding)
        whenever(paykitPaymentProofRepo.backupSnapshot()).thenReturn(listOf(original, unrelated))
        for (transfer in listOf(false, true)) {
            whenever(onchainSendAttemptStore.backupSnapshot(0)).thenReturn(unsigned.copy(isTransfer = transfer))
            assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)
        }
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())
    }

    @Test
    fun `wallet backup exports and restores shared active guard before original proof`() = test {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/candidate-fee-rates-golden.json")).readBytes()
        val golden = json.decodeFromString<WalletBackupV1>(bytes.decodeToString())
        val state = requireNotNull(golden.paykitPaymentState)
        val wire = requireNotNull(state.activeOnchainAttempt)
        val attempt = wire.restored("regtest", wire.wallet.binding, WalletScope.default, 0)
        whenever(onchainSendAttemptStore.backupSnapshot(0)).thenReturn(attempt)
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn(wire.wallet.binding)
        whenever(paykitPaymentProofRepo.backupSnapshot()).thenReturn(state.pendingProofs)
        val data = argumentCaptor<ByteArray>()
        assertTrue(sut.triggerBackup(BackupCategory.WALLET).isSuccess)
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.WALLET.name), data.capture()) }
        val exported = json.decodeFromString<WalletBackupV1>(data.firstValue.decodeToString())
        assertEquals(wire, exported.paykitPaymentState?.activeOnchainAttempt)
        stubWalletBackup(paykitPaymentState = state)
        sut.performFullRestoreFromLatestBackup().getOrThrow()
        val ordered = org.mockito.kotlin.inOrder(onchainSendAttemptStore, paykitPaymentProofRepo)
        ordered.verify(onchainSendAttemptStore).restoreActive(attempt)
        ordered.verify(paykitPaymentProofRepo).restoreBackup(state.pendingProofs)
    }

    @Test
    fun `invalid unrelated proof fails restore before installing the guard`() = test {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/candidate-fee-rates-golden.json")).readBytes()
        val state = requireNotNull(json.decodeFromString<WalletBackupV1>(bytes.decodeToString()).paykitPaymentState)
        val wire = requireNotNull(state.activeOnchainAttempt)
        val invalid = state.pendingProofs.first().copy(
            requestId = state.pendingProofs.first().requestId.copy(
                paymentRequestId = "550e8400-e29b-41d4-a716-446655440099"
            ),
            kind = "unsupported-proof",
        )
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn(wire.wallet.binding)
        stubWalletBackup(paykitPaymentState = state.copy(pendingProofs = state.pendingProofs + invalid))
        assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
        verify(onchainSendAttemptStore, never()).restoreActive(any())
        verify(paykitPaymentProofRepo, never()).restoreBackup(any())
        verify(vssBackupClient, never()).putObject(any(), any())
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
    fun `conflicting original fee fails restore before installing the guard`() = test {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/candidate-fee-rates-golden.json")).readBytes()
        val state = requireNotNull(json.decodeFromString<WalletBackupV1>(bytes.decodeToString()).paykitPaymentState)
        val wire = requireNotNull(state.activeOnchainAttempt)
        val conflicting = requireNotNull(wire.candidateFeeRates) + (wire.candidateTxids.first() to "3")
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn(wire.wallet.binding)
        stubWalletBackup(
            paykitPaymentState = state.copy(activeOnchainAttempt = wire.copy(candidateFeeRates = conflicting))
        )
        assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
        verify(onchainSendAttemptStore, never()).restoreActive(any())
        verify(paykitPaymentProofRepo, never()).restoreBackup(any())
        verify(vssBackupClient, never()).putObject(any(), any())
    }

    @Test
    fun `mismatched funding amount fails restore before installing the guard`() = test {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/candidate-fee-rates-golden.json")).readBytes()
        val state = requireNotNull(json.decodeFromString<WalletBackupV1>(bytes.decodeToString()).paykitPaymentState)
        val original = requireNotNull(state.activeOnchainAttempt)
        val wire = original.copy(
            requestId = null,
            payerIdentity = null,
            orderId = "original-order",
            transfer = to.bitkit.models.ActiveOnchainAttemptBackup.Transfer("2000", "3000", "900", "1000"),
        )
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn(wire.wallet.binding)
        stubWalletBackup(paykitPaymentState = state.copy(pendingProofs = emptyList(), activeOnchainAttempt = wire))
        assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
        verify(onchainSendAttemptStore, never()).restoreActive(any())
        verify(paykitPaymentProofRepo, never()).restoreBackup(any())
        verify(lightningRepo, never()).completeAcceptedOrdinaryFollowup(any())
        verify(vssBackupClient, never()).putObject(any(), any())
    }

    @Test
    fun `missing successor fee blocks restore before installing the guard`() = test {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/candidate-fee-rates-golden.json")).readBytes()
        val state = requireNotNull(json.decodeFromString<WalletBackupV1>(bytes.decodeToString()).paykitPaymentState)
        val wire = requireNotNull(state.activeOnchainAttempt)
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn(wire.wallet.binding)
        stubWalletBackup(paykitPaymentState = state.copy(activeOnchainAttempt = wire.copy(candidateFeeRates = null)))
        assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
        verify(onchainSendAttemptStore, never()).restoreActive(any())
        verify(paykitPaymentProofRepo, never()).restoreBackup(any())
        verify(vssBackupClient, never()).putObject(any(), any())
    }

    @Test
    fun `malformed active contact fails restore before installing the guard`() = test {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/candidate-fee-rates-golden.json")).readBytes()
        val state = requireNotNull(json.decodeFromString<WalletBackupV1>(bytes.decodeToString()).paykitPaymentState)
        val wire = requireNotNull(state.activeOnchainAttempt)
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn(wire.wallet.binding)
        stubWalletBackup(
            paykitPaymentState = state.copy(
                activeOnchainAttempt = wire.copy(
                    followup = requireNotNull(wire.followup).copy(
                        contact = kotlinx.serialization.json.JsonPrimitive(123),
                    ),
                )
            )
        )
        assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
        verify(onchainSendAttemptStore, never()).restoreActive(any())
        verify(paykitPaymentProofRepo, never()).restoreBackup(any())
        verify(vssBackupClient, never()).putObject(any(), any())
    }

    @Test
    fun `wrong active binding or proof blocks restore without clearing guard or publishing empty backup`() = test {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/candidate-fee-rates-golden.json")).readBytes()
        val state = requireNotNull(json.decodeFromString<WalletBackupV1>(bytes.decodeToString()).paykitPaymentState)
        val wire = requireNotNull(state.activeOnchainAttempt)
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn("00".repeat(32))
        stubWalletBackup(paykitPaymentState = state)
        assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
        verify(onchainSendAttemptStore, never()).restoreActive(any())
        verify(paykitPaymentProofRepo, never()).restoreBackup(any())
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn(wire.wallet.binding)
        stubWalletBackup(
            paykitPaymentState = state.copy(
                pendingProofs = state.pendingProofs.map {
                    it.copy(onchainWalletId = "foreign-hardware")
                }
            )
        )
        assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
        verify(onchainSendAttemptStore, never()).restoreActive(any())
        verify(paykitPaymentProofRepo, never()).restoreBackup(any())
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())
    }

    @Test
    fun `invalid restored recipient cannot install a blocking wallet guard`() = test {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/candidate-fee-rates-golden.json")).readBytes()
        val state = requireNotNull(json.decodeFromString<WalletBackupV1>(bytes.decodeToString()).paykitPaymentState)
        val wire = requireNotNull(state.activeOnchainAttempt)
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn(wire.wallet.binding)
        whenever(
            coreService.validateBitcoinAddress(wire.address)
        ).thenThrow(IllegalArgumentException("invalid address"))
        stubWalletBackup(paykitPaymentState = state)
        assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
        verify(onchainSendAttemptStore, never()).restoreActive(any())
        verify(paykitPaymentProofRepo, never()).restoreBackup(any())
    }

    @Test
    fun `wrong network restored recipient cannot install a blocking wallet guard`() = test {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/candidate-fee-rates-golden.json")).readBytes()
        val state = requireNotNull(json.decodeFromString<WalletBackupV1>(bytes.decodeToString()).paykitPaymentState)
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
        verify(paykitPaymentProofRepo, never()).restoreBackup(any())
    }

    @Test
    fun `missing active followup blocks restore before installing a wallet guard`() = test {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/candidate-fee-rates-golden.json")).readBytes()
        val state = requireNotNull(json.decodeFromString<WalletBackupV1>(bytes.decodeToString()).paykitPaymentState)
        val wire = requireNotNull(state.activeOnchainAttempt)
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn(wire.wallet.binding)
        stubWalletBackup(paykitPaymentState = state.copy(activeOnchainAttempt = wire.copy(followup = null)))

        assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
        verify(onchainSendAttemptStore, never()).restoreActive(any())
        verify(paykitPaymentProofRepo, never()).restoreBackup(any())
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())
    }

    @Test
    fun `Pubky unavailable does not prevent acknowledged USDT recovery backup`() = test {
        whenever(privatePaykitRepo.backupSnapshot()).thenReturn(
            Result.failure(PaykitException.SharedStateBusy("shared_state_busy", "lock unavailable")),
        )
        try {
            assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)
            sut.persistUsdtRecoveryBackup("same-signed-operation").getOrThrow()
            val payload = argumentCaptor<ByteArray>()
            verify(vssBackupClient).putObject(argThat { startsWith(UsdtRecoveryBackupStore.PREFIX) }, payload.capture())
            assertEquals(
                "same-signed-operation",
                json.decodeFromString<UsdtRecoveryBackupV1>(payload.firstValue.decodeToString()).usdtWallet,
            )
            verify(privatePaykitRepo, times(1)).backupSnapshot()
            verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())
        } finally {
            sut.reset()
        }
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
    fun `restart after legacy migration restores only pending USDT state`() = test {
        whenever(keychain.exists(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(false)
        sut.performFullRestoreFromLatestBackup().getOrThrow()
        verify(keychain).delete(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name)
        verify(privatePaykitRepo, never()).restoreBackup(anyOrNull())
        verify(vssBackupClient, never()).getObject(BackupCategory.METADATA.name)
        verify(vssBackupClient, never()).getObject(BackupCategory.SETTINGS.name)
        verify(keychain, never()).upsertString(eq(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name), any())
    }

    @Test
    fun `failed journal import retains legacy recovery and blocks replacement across restart`() = test {
        val key = Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name
        // An earlier app version left only this gate
        var retained: String? = ""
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

        assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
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
        verify(privatePaykitRepo, never()).restoreBackup(anyOrNull())
        verify(vssBackupClient, never()).getObject(BackupCategory.METADATA.name)
        verify(keychain, never()).upsertString(eq(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name), any())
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
    fun `full restore should fail when private Paykit reservations fail to restore`() = test {
        stubWalletBackup()
        whenever { privatePaykitAddressReservationRepo.restoreBackup(anyOrNull(), any()) }
            .thenReturn(Result.failure(BackupRepoTestError("restore failed")))

        val result = sut.performFullRestoreFromLatestBackup()

        assertTrue(result.isFailure)
        verify(privatePaykitRepo, never()).restoreBackup(any())
        verify(settingsStore, never()).update(any())
    }

    @Test
    fun `failed Paykit restore retains its payload and blocks replacement backups until retry succeeds`() = test {
        whenever(pubkyRepo.publicKey).thenReturn(MutableStateFlow("pubky-test-identity"))
        val key = Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name
        var retained: String? = null
        whenever(keychain.exists(key)).thenAnswer { retained != null }
        whenever(keychain.loadString(key)).thenAnswer { retained }
        whenever(keychain.delete(key)).thenAnswer {
            retained = null
            Unit
        }
        whenever(keychain.upsertString(eq(key), any())).thenAnswer {
            retained = it.getArgument(1)
            Unit
        }
        whenever(vssBackupClient.getObject(BackupCategory.WALLET.name))
            .thenReturn(Result.failure(BackupRepoTestError("download failed")))
        assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
        assertEquals("", retained)
        assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)

        stubWalletBackup(
            paykitSdkBackupState = "saved-sdk-state",
            paykitPaymentState = PaykitPaymentStateBackup(emptyMap(), emptyList()),
        )
        whenever(privatePaykitRepo.restoreBackup("saved-sdk-state"))
            .thenReturn(Result.failure(BackupRepoTestError("unreadable state")))

        assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
        assertEquals(
            "saved-sdk-state",
            json.decodeFromString<WalletBackupV1>(requireNotNull(retained)).paykitSdkBackupState,
        )
        assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())
        verify(settingsStore, never()).update(any())
        verify(paykitPaymentRequestRepo, never()).activate(any())

        whenever(vssBackupClient.getObject(BackupCategory.WALLET.name))
            .thenReturn(Result.failure(BackupRepoTestError("download unavailable")))
        assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
        assertEquals(
            "saved-sdk-state",
            json.decodeFromString<WalletBackupV1>(requireNotNull(retained)).paykitSdkBackupState,
        )

        whenever(privatePaykitRepo.restoreBackup("saved-sdk-state")).thenReturn(Result.success(Unit))
        assertTrue(sut.performFullRestoreFromLatestBackup().isSuccess)
        assertNull(retained)
        verify(vssBackupClient, times(2)).getObject(BackupCategory.WALLET.name)
        verify(paykitPaymentRequestRepo).activate("pubky-test-identity")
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
    fun `metadata quarantine failure blocks restore and replacement backups until retry retains exposure`() = test {
        val publicAddress = "bcrt1qpublic"
        val reservationStore = stubPublicAddressRestore(
            publicAddress,
            quarantineFailure = BackupRepoTestError("reservation store unavailable"),
        )
        var cacheRestored = false

        val result = sut.performFullRestoreFromLatestBackup(onCacheRestored = { cacheRestored = true })

        assertTrue(result.isFailure)
        assertFalse(sut.isRestoring.value)
        assertFalse(cacheRestored)
        assertFalse(settingsData.value.backupVerified)
        assertTrue(sut.hasPendingWalletRestore())
        assertEquals("", keychain.loadString(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name))
        assertTrue(keychain.exists(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name))
        assertEquals(publicAddress, pendingPublicAddressRestoreRecord("address")["address"]?.jsonPrimitive?.content)
        assertEquals("", cacheData.value.onchainAddress)
        assertTrue(reservationStore.data.first().quarantinedPublicAddresses.isEmpty())
        BackupCategory.entries.filterNot { it == BackupCategory.METADATA }.forEach {
            verify(vssBackupClient, never()).getObject(it.name)
        }
        verify(privatePaykitRepo, never()).restoreBackup(anyOrNull())
        verify(settingsStore, never()).restoreFromBackup(any())
        verify(settingsStore, never()).update(any())
        verify(keychain, never()).delete(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)

        sut = createSut(reservationRepo = createReservationRepo(reservationStore))
        assertTrue(sut.hasPendingWalletRestore())
        assertTrue(keychain.exists(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name))
        assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)
        assertTrue(sut.persistWalletBackup().isFailure)
        verify(vssBackupClient, never()).putObject(any(), any())

        sut.performFullRestoreFromLatestBackup(onCacheRestored = { cacheRestored = true }).getOrThrow()

        assertTrue(cacheRestored)
        assertTrue(settingsData.value.backupVerified)
        assertTrue(settingsData.value.sharesPrivatePaykitEndpoints)
        assertFalse(settingsData.value.sharesPublicPaykitEndpoints)
        assertFalse(settingsData.value.legacyPublicAddressQuarantinePending)
        assertFalse(sut.hasPendingWalletRestore())
        assertFalse(keychain.exists(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name))
        assertNull(keychain.loadString(Keychain.Key.PAYKIT_PENDING_PUBLIC_ADDRESS_RESTORE.name))
        assertEquals("", cacheData.value.onchainAddress)
        assertEquals(setOf(publicAddress), reservationStore.data.first().quarantinedPublicAddresses)
        verify(privatePaykitRepo).restoreBackup(null)

        val restartedReservations = createReservationRepo(reservationStore)
        assertTrue(restartedReservations.isUnavailableForReusableReceive(publicAddress))
        sut = createSut(reservationRepo = restartedReservations)
        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        val uploaded = argumentCaptor<ByteArray>()
        verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), uploaded.capture())
        val walletBackup = json.decodeFromString<WalletBackupV1>(uploaded.firstValue.decodeToString())
        assertEquals(listOf(publicAddress), walletBackup.publicPaykitLegacyAddresses)
    }

    @Test
    fun `pending public address restore retains exposure when retry metadata is unavailable`() = test {
        val publicAddress = "bcrt1qpublic"
        val reservationStore = stubPublicAddressRestore(
            publicAddress,
            quarantineFailure = BackupRepoTestError("reservation store unavailable"),
        )
        assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
        assertTrue(sut.hasPendingWalletRestore())
        assertFalse(settingsData.value.backupVerified)

        sut = createSut(reservationRepo = createReservationRepo(reservationStore))
        whenever(vssBackupClient.getObject(BackupCategory.METADATA.name))
            .thenReturn(Result.failure(BackupRepoTestError("metadata download unavailable")))

        val result = sut.performFullRestoreFromLatestBackup()

        assertFalse(sut.isRestoring.value)
        if (result.isSuccess) {
            assertEquals(setOf(publicAddress), reservationStore.data.first().quarantinedPublicAddresses)
            assertTrue(settingsData.value.backupVerified)
            assertFalse(sut.hasPendingWalletRestore())
            val restartedReservations = createReservationRepo(reservationStore)
            assertTrue(restartedReservations.isUnavailableForReusableReceive(publicAddress))
            sut = createSut(reservationRepo = restartedReservations)
            sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

            val uploaded = argumentCaptor<ByteArray>()
            verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), uploaded.capture())
            val walletBackup = json.decodeFromString<WalletBackupV1>(uploaded.firstValue.decodeToString())
            assertEquals(listOf(publicAddress), walletBackup.publicPaykitLegacyAddresses)
        } else {
            assertFalse(settingsData.value.backupVerified)
            assertTrue(sut.hasPendingWalletRestore())
            assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)
            verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())
        }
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

    @Test
    fun `a restore that died after its seed uploads nothing, and a server without a backup ends it`() = test {
        stubPublicAddressRestore("bcrt1qpublic")
        whenever { vssBackupClient.getObject(any()) }.thenReturn(Result.success(null))
        // What the seed was stored with
        keychain.upsertString(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name, "")
        assertTrue(sut.hasPendingWalletRestore())
        assertTrue(sut.persistWalletBackup().isFailure)
        listOf(BackupCategory.WALLET, BackupCategory.SETTINGS, BackupCategory.WIDGETS, BackupCategory.METADATA)
            .forEach { assertTrue(sut.triggerBackup(it).isFailure, "$it") }
        assertIs<WalletBackupRestorePendingError>(sut.triggerBackup(BackupCategory.SPARK_EXIT).exceptionOrNull())
        assertIs<WalletBackupRestorePendingError>(sut.triggerBackup(BackupCategory.USDT_RECOVERY).exceptionOrNull())
        verify(sparkRepo, never()).exitBackup()
        verify(vssBackupClient, never()).putObject(any(), any())

        assertEquals(emptySet(), sut.performFullRestoreFromLatestBackup().getOrThrow())

        assertFalse(sut.hasPendingWalletRestore())
    }

    @Test
    fun `uploads held back by an owed restore never warn and go up once it is settled`() = test {
        val held = listOf(BackupCategory.SETTINGS, BackupCategory.WIDGETS, BackupCategory.SPARK_EXIT)
        val statuses = stubHeldBackups(held)

        try {
            sut.startObservingBackups()
            runCurrent()
            // Also one the app asked for by itself
            assertTrue(sut.triggerBackup(BackupCategory.SETTINGS).isFailure)
            advanceTimeBy(3.hours.inWholeMilliseconds)
            runCurrent()

            verify(vssBackupClient, never()).putObject(any(), any())
            held.forEach { assertTrue(statuses.value.getValue(it).isRequired, "$it") }

            sut.performFullRestoreFromLatestBackup().getOrThrow()
            advanceTimeBy(2.minutes.inWholeMilliseconds)
            runCurrent()

            held.forEach { verify(vssBackupClient).putObject(eq(it.name), any()) }
            verify(context, never()).getString(R.string.settings__backup__failed_title)
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `a restore that fails after its wallet part lets the held uploads go up, and one before it does not`() = test {
        val held = listOf(BackupCategory.SETTINGS, BackupCategory.WIDGETS)
        val statuses = stubHeldBackups(held)
        val timeout = Result.failure<VssItem?>(VssReadTimedOut(1.seconds))

        try {
            sut.startObservingBackups()
            whenever { vssBackupClient.getObject(BackupCategory.WALLET.name) }.thenReturn(timeout)
            assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
            advanceTimeBy(40.minutes.inWholeMilliseconds)
            runCurrent()

            assertTrue(sut.hasPendingWalletRestore())
            verify(vssBackupClient, never()).putObject(any(), any())
            held.forEach { assertTrue(statuses.value.getValue(it).isRequired, "$it") }

            whenever { vssBackupClient.getObject(BackupCategory.WALLET.name) }.thenReturn(Result.success(null))
            whenever { vssBackupClient.getObject(BackupCategory.ACTIVITY.name) }.thenReturn(timeout)
            sut.setRestorePending(true)
            assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
            assertFalse(sut.hasPendingWalletRestore())
            runCurrent()
            verify(vssBackupClient, never()).putObject(any(), any())

            // The screen ends the announced restore, and the user goes on without the rest
            sut.setRestorePending(false)
            advanceTimeBy(10.seconds.inWholeMilliseconds)
            runCurrent()
            held.forEach { verify(vssBackupClient).putObject(eq(it.name), any()) }

            advanceTimeBy(31.minutes.inWholeMilliseconds)
            runCurrent()
            verify(context, never()).getString(R.string.settings__backup__failed_title)
        } finally {
            sut.stopObservingBackups()
        }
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
            openPayments = listOf(StoredOnchainOpenPayment(listOf("of another phone"))),
        )
        cacheData.value = AppCacheData(openPayments = listOf(StoredOnchainOpenPayment(listOf("of this phone"))))
        stubMetadataRestore(envelope = metadataEnvelope(cache = backedUp))

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertNull(cacheData.value.usdtDisplayBalance)
        assertEquals(emptyList(), cacheData.value.openPayments)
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
        stubHeldTagRows(null)

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertEquals(listOf(preActivityMetadata()).tagRowIds(), heldTagRows())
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
    fun `a restore without a metadata backup still holds older invoices`() = test {
        whenever { cacheStore.update(any()) }.thenAnswer {
            cacheData.update(it.getArgument<(AppCacheData) -> AppCacheData>(0))
        }

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertNotNull(cacheData.value.sparkHistoryUnseededSince)
        assertNotNull(cacheData.value.sparkRestoredAt)
    }

    @Test
    fun `a metadata restore brings back the kept node sends`() = test {
        val publicAddress = "bcrt1qpublic"
        stubPublicAddressRestore(publicAddress)
        stubMetadataRestore(
            envelope = metadataEnvelope(
                metadata = listOf(preActivityMetadata()),
                cache = AppCacheData(
                    onchainAddress = publicAddress,
                    ldkSendHashes = listOf("hash"),
                ),
            ),
        )

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertEquals(listOf("hash"), cacheData.value.ldkSendHashes)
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
            val held = { cache: AppCacheData -> cache.backupStatuses[BackupCategory.METADATA]?.heldTagRowIds }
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
        verify(privatePaykitRepo).restoreBackup(null)
        assertTrue(createReservationRepo(reservationStore).isUnavailableForReusableReceive(publicAddress))
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.METADATA.name), any())
        assertFalse(failCacheWrite, "the metadata cache write never failed")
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
    fun `metadata replacement waits for normal wallet upload after local exposure restore`() = test {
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
        val connectionStatus = BackupItemStatus(synced = 10, required = 20)
        cacheData.update {
            it.copy(backupStatuses = mapOf(BackupCategory.LIGHTNING_CONNECTIONS to connectionStatus))
        }

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertTrue(settingsData.value.backupVerified)
        assertFalse(sut.hasPendingWalletRestore())
        assertEquals(setOf(publicAddress), reservationStore.data.first().quarantinedPublicAddresses)
        assertEquals(legacyMetadata, remote.getValue(BackupCategory.METADATA.name).decodeToString())
        assertTrue(cacheData.value.backupStatuses.getValue(BackupCategory.WALLET).isRequired)
        assertTrue(cacheData.value.backupStatuses.getValue(BackupCategory.METADATA).isRequired)
        assertEquals(connectionStatus, cacheData.value.backupStatuses[BackupCategory.LIGHTNING_CONNECTIONS])
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())

        sut.triggerBackup(BackupCategory.METADATA)
        assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)
        sut.triggerBackup(BackupCategory.METADATA)
        assertEquals(legacyMetadata, remote.getValue(BackupCategory.METADATA.name).decodeToString())
        assertTrue(cacheData.value.backupStatuses.getValue(BackupCategory.WALLET).isRequired)
        assertTrue(cacheData.value.backupStatuses.getValue(BackupCategory.METADATA).isRequired)
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.METADATA.name), any())

        walletUploadAvailable = true
        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()
        val wallet = json.decodeFromString<WalletBackupV1>(remote.getValue(BackupCategory.WALLET.name).decodeToString())
        assertEquals(listOf(publicAddress), wallet.publicPaykitLegacyAddresses)
        sut.triggerBackup(BackupCategory.METADATA).getOrThrow()
        val metadata = json.decodeFromString<MetadataBackupV1>(
            remote.getValue(BackupCategory.METADATA.name).decodeToString(),
        )
        assertEquals("", metadata.cache.onchainAddress)
        assertEquals(BackupCategory.WALLET.name, uploadedCategories.first())
        assertTrue(uploadedCategories.indexOf(BackupCategory.METADATA.name) > 0)
        assertFalse(cacheData.value.backupStatuses.getValue(BackupCategory.WALLET).isRequired)
        assertFalse(cacheData.value.backupStatuses.getValue(BackupCategory.METADATA).isRequired)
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
    fun `automatic wallet backup marks failure when Paykit snapshot fails`() = test {
        whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(3_000))
        whenever { privatePaykitRepo.backupSnapshot() }
            .thenReturn(Result.failure(BackupRepoTestError("paykit session missing capabilities")))
        val backupStatuses = MutableStateFlow(
            mapOf(
                BackupCategory.WALLET to BackupItemStatus(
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

            verify(privatePaykitRepo).backupSnapshot()
            verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())
            val status = backupStatuses.value.getValue(BackupCategory.WALLET)
            assertTrue(status.isRequired)
            assertFalse(status.running)

            advanceTimeBy(5_000)
            runCurrent()

            // still one attempt: the failed timestamp suppresses a retry until data changes again
            verify(privatePaykitRepo, times(1)).backupSnapshot()
            verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `automatic wallet backup resumes once the identity can be exported again`() = test {
        whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(3_000))
        whenever(pubkyRepo.hasIdentityForBackup()).thenReturn(true)
        val backupStatuses = MutableStateFlow(
            mapOf(BackupCategory.WALLET to BackupItemStatus(synced = 1_000, required = 2_000)),
        )
        val allowWalletClear = CompletableDeferred<Unit>().apply { complete(Unit) }
        stubBackupStatuses(backupStatuses, allowWalletClear) {}
        stubBackupObservers()

        try {
            sut.startObservingBackups()
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())

            whenever(privatePaykitRepo.backupSnapshot()).thenReturn(
                Result.success(PrivatePaykitBackupSnapshot("fresh-sdk-state", 0)),
            )
            advanceTimeBy(30_000)
            runCurrent()

            verify(vssBackupClient, times(1)).putObject(eq(BackupCategory.WALLET.name), any())
        } finally {
            sut.stopObservingBackups()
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
            "error sending request for url (https://example.com/deleteObject)",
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
    fun `wallet backup retries after a busy Paykit shared state`() = test {
        whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(3_000))
        whenever { privatePaykitRepo.backupSnapshot() }
            .thenReturn(Result.failure(PaykitException.SharedStateBusy("shared_state_busy", "locked")))
            .thenReturn(Result.success(PrivatePaykitBackupSnapshot(null, 0)))
        val backupStatuses = MutableStateFlow(
            mapOf(
                BackupCategory.WALLET to BackupItemStatus(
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
            verify(privatePaykitRepo, times(1)).backupSnapshot()
            verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())

            advanceTimeBy(20_000)
            runCurrent()

            verify(privatePaykitRepo, times(2)).backupSnapshot()
            verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), any())
            assertFalse(backupStatuses.value.getValue(BackupCategory.WALLET).isRequired)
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
        whenever { privatePaykitRepo.backupSnapshot() }
            .thenReturn(Result.failure(PaykitException.SharedStateBusy("shared_state_busy", "locked")))
            .thenReturn(Result.success(PrivatePaykitBackupSnapshot(null, 0)))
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
        verify(privatePaykitRepo).backupSnapshot()
        sut.stopObservingBackups()
        sut.startObservingBackups()
        try {
            advanceTimeBy(20_000)
            runCurrent()
            verify(privatePaykitRepo, times(1)).backupSnapshot()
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
            verify(privatePaykitRepo, never()).backupSnapshot()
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
    fun `acknowledged removal wakes the suppressed wallet category after delayed completion`() = test {
        val removal = ProfileRemovalStore.inMemoryForTesting()
        val attempt = UUID.randomUUID().toString()
        removal.withAccess(attempt) { removal.begin(attempt) }
        whenever(clock.now()).thenAnswer { Instant.fromEpochMilliseconds(3_000 + currentTime) }
        val statuses = MutableStateFlow(
            mapOf(BackupCategory.WALLET to BackupItemStatus(synced = 1_000, required = 2_000))
        )
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        stubMetadataBackupReads()
        val metadataVersion = MutableStateFlow(0L)
        val walletVersion = MutableStateFlow(0L)
        whenever(pubkyRepo.backupStateVersion).thenReturn(metadataVersion)
        whenever(privatePaykitRepo.backupStateVersion).thenReturn(walletVersion)
        whenever { privatePaykitRepo.backupSnapshot() }.doSuspendableAnswer {
            runCatching {
                removal.requireNoPending()
                PrivatePaykitBackupSnapshot(null, 0)
            }
        }
        try {
            sut.startObservingBackups()
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            verify(privatePaykitRepo, times(1)).backupSnapshot()
            verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())
            advanceTimeBy(20_000)
            runCurrent()
            verify(privatePaykitRepo, times(1)).backupSnapshot()
            removal.withAccess(attempt) { removal.complete(attempt) }
            metadataVersion.value++
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            // Pubky metadata notifications cannot release a failed WALLET capture.
            verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())
            assertTrue(statuses.value.getValue(BackupCategory.WALLET).isRequired)
            walletVersion.value++
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            verify(privatePaykitRepo, times(2)).backupSnapshot()
            verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), any())
            assertFalse(statuses.value.getValue(BackupCategory.WALLET).isRequired)
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `wallet backup retains pending work while profile removal owns the SDK`() = test {
        whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(3_000))
        whenever { privatePaykitRepo.backupSnapshot() }
            .thenReturn(
                Result.failure(AppError(PaykitException.Storage("profile_removal_in_progress", "removal owns SDK")))
            )
            .thenReturn(Result.success(PrivatePaykitBackupSnapshot(null, 0)))
        val backupStatuses = MutableStateFlow(
            mapOf(
                BackupCategory.WALLET to BackupItemStatus(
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
            verify(privatePaykitRepo, times(1)).backupSnapshot()
            verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())

            advanceTimeBy(20_000)
            runCurrent()

            verify(privatePaykitRepo, times(2)).backupSnapshot()
            verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), any())
            assertFalse(backupStatuses.value.getValue(BackupCategory.WALLET).isRequired)
        } finally {
            sut.stopObservingBackups()
        }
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
        whenever(privatePaykitRepo.backupSnapshot()).thenReturn(
            Result.failure(PaykitException.SharedStateBusy("shared_state_busy", "lock unavailable")),
        )
        sut.persistUsdtRecoveryBackup("same-signed-operation").getOrThrow()
        verify(vssBackupClient).putObject(argThat { startsWith(UsdtRecoveryBackupStore.PREFIX) }, any())
        verify(privatePaykitRepo, never()).backupSnapshot()
        sut.reset()
    }

    @Test
    fun `wipe admission drains a backup queued at the real SDK operation barrier`() = test {
        val sdkLock = PaykitSdkOperationLock()
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val exportQueued = CompletableDeferred<Unit>()
        val blocker = async {
            sdkLock.withLock {
                held.complete(Unit)
                release.await()
            }
        }
        held.await()
        val statuses = MutableStateFlow(mapOf(BackupCategory.WALLET to BackupItemStatus(required = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        var exported = false
        whenever { privatePaykitRepo.backupSnapshot() }.doSuspendableAnswer {
            exportQueued.complete(Unit)
            sdkLock.withLock(PaykitSdkOperationLock.Priority.Background) {
                exported = true
                Result.success(PrivatePaykitBackupSnapshot(null, 0))
            }
        }
        sut.startObservingBackups()
        advanceTimeBy(5_000)
        runCurrent()
        exportQueued.await()
        val wipe = async {
            sut.setWiping(true)
            connectionRecoveryFixture(settingsStore, keychain, vssClients).withIdentityChange(
                beforeClientsSuspend = { sut.reset() },
            ) {
                sdkLock.withWalletWipe { }
            }
        }
        runCurrent()
        try {
            release.complete(Unit)
            withTimeout(5.seconds) { wipe.await() }
            blocker.await()
            assertFalse(exported)
            verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())
        } finally {
            release.complete(Unit)
            sut.reset()
        }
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
    fun `busy wallet backup retries after observation pauses and resumes`() = test {
        whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(3_000))
        whenever { privatePaykitRepo.backupSnapshot() }
            .thenReturn(Result.failure(PaykitException.SharedStateBusy("shared_state_busy", "locked")))
            .thenReturn(Result.success(PrivatePaykitBackupSnapshot(null, 0)))
        val backupStatuses = MutableStateFlow(
            mapOf(BackupCategory.WALLET to BackupItemStatus(synced = 1_000, required = 2_000))
        )
        val allowWalletClear = CompletableDeferred<Unit>().apply { complete(Unit) }
        stubBackupStatuses(backupStatuses, allowWalletClear) {}
        stubBackupObservers()

        try {
            sut.startObservingBackups()
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            sut.stopObservingBackups()
            advanceTimeBy(20_000)
            runCurrent()
            verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())

            sut.startObservingBackups()
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()

            verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), any())
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `busy wallet backup still warns once it stays pending past the failure window`() = test {
        val startedAt = currentTime
        whenever(clock.now()).thenAnswer { Instant.fromEpochMilliseconds(3_000 + currentTime - startedAt) }
        whenever { privatePaykitRepo.backupSnapshot() }
            .thenReturn(Result.failure(PaykitException.SharedStateBusy("shared_state_busy", "locked")))
        whenever(context.getString(R.string.settings__backup__failed_title)).thenReturn("Backup failed")
        whenever(context.getString(R.string.settings__backup__failed_message)).thenReturn("Retrying")
        val backupStatuses = MutableStateFlow(
            mapOf(BackupCategory.WALLET to BackupItemStatus(synced = 1_000, required = 2_000))
        )
        val allowWalletClear = CompletableDeferred<Unit>().apply { complete(Unit) }
        stubBackupStatuses(backupStatuses, allowWalletClear) {}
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
    fun `full restore should fail when Paykit initialization fails without a saved SDK backup`() = test {
        stubWalletBackup()
        whenever { privatePaykitRepo.restoreBackup(anyOrNull()) }
            .thenReturn(Result.failure(BackupRepoTestError("restore failed")))

        val result = sut.performFullRestoreFromLatestBackup()

        assertTrue(result.isFailure)
        verify(settingsStore, never()).update(any())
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
    fun `wallet backup round trips public address exclusions alongside reservation floors`() = test {
        val legacy = setOf("bcrt1qpublic")
        val floors = mapOf("nativeSegwit" to 8)
        whenever(privatePaykitAddressReservationRepo.quarantinedPublicAddressesSnapshot()).thenReturn(legacy)
        whenever(privatePaykitAddressReservationRepo.backupSnapshot()).thenReturn(Result.success(floors))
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

    @Test
    fun `wallet backup carries the receive indexes and a restore hands them to the wallet`() = test {
        val wiped = OnchainWalletFloors(restored = true)
        floorStore.update(0) { wiped.raise(OnchainAccount(AddressType.P2WPKH), 29u) }
        val stored = uploadedWallet()
        assertEquals(mapOf("nativeSegwit" to JsonPrimitive(29)), stored.onchainReceiveIndexes?.jsonObject?.toMap())

        floorStore.update(0) { wiped }
        stubStoredWallet(json.encodeToString(stored))
        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertEquals(wiped.withBackupIndexes(mapOf(AddressType.P2WPKH to 29u)), floorStore.load(0))
    }

    @Test
    fun `a receive index that is handed out marks the wallet backup and nothing else of the record does`() = test {
        val statuses = MutableStateFlow(emptyMap<BackupCategory, BackupItemStatus>())
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        floorStore.update(0) { OnchainWalletFloors() }
        try {
            sut.startObservingBackups()
            runCurrent()
            floorStore.update(0) { it?.copy(syncedOnce = true) }
            runCurrent()
            assertFalse(statuses.value[BackupCategory.WALLET]?.isRequired == true)

            floorStore.update(0) { it?.raise(OnchainAccount(AddressType.P2WPKH), 0u) }
            runCurrent()
            assertTrue(statuses.value.getValue(BackupCategory.WALLET).isRequired)
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `wallet backup leaves out receive indexes it cannot read`() = test {
        floorStore.update(0) { OnchainWalletFloors().raise(OnchainAccount(AddressType.P2WPKH), 29u) }
        floorsError = IOException("disk")

        assertEquals(JsonNull, uploadedWallet().onchainReceiveIndexes ?: JsonNull)
    }

    @Test
    fun `a wallet backup without readable receive indexes restores as before`() = test {
        val wiped = OnchainWalletFloors(restored = true)
        floorStore.update(0) { wiped }
        listOf("wallet-receive-indexes-missing", "wallet-receive-indexes-undecodable").forEach { name ->
            stubStoredWallet(requireNotNull(javaClass.getResourceAsStream("/$name.json")).reader().readText())
            sut.performFullRestoreFromLatestBackup().getOrThrow()
            assertEquals(wiped, floorStore.load(0))
        }
    }

    @Test
    fun `a wallet restores although its receive indexes cannot be written`() = test {
        val wiped = OnchainWalletFloors(restored = true)
        floorStore.update(0) { wiped }
        stubStoredWallet("""{"createdAt": 1, "transfers": [], "onchainReceiveIndexes": {"nativeSegwit": 29}}""")
        floorsWriteError = IOException("disk")

        assertFalse(BackupCategory.WALLET in sut.performFullRestoreFromLatestBackup().getOrThrow())

        // What comes after the indexes was restored as well
        verify(privatePaykitAddressReservationRepo).restoreBackup(anyOrNull(), any())
        assertEquals(wiped, floorStore.load(0))
    }

    @Test
    fun `a merge during use raises no receive index`() = test {
        val floors = OnchainWalletFloors().raise(OnchainAccount(AddressType.P2WPKH), 4u)
        floorStore.update(0) { floors }
        val merged = """{"onchainReceiveIndexes": {"nativeSegwit": 40, "taproot": 7}}""".toByteArray()
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenReturn(merged)
        storeWalletCopy(merged)

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()
        runCurrent()

        assertEquals(floors, floorStore.load(0))
    }

    @Test
    fun `wallet backup names the highest paid receive index to released versions`() = test {
        // In the device run 3.2.1 knew the addresses up to 7, a transfer from Spark was paid to 8 and 9 was only shown
        val segwit = OnchainAccount(AddressType.P2WPKH)
        floorStore.update(0) {
            OnchainWalletFloors().paid(segwit, 5u).paid(segwit, 8u).paid(segwit, 2u).raise(segwit, 9u)
        }

        val stored = uploadedWallet()

        assertEquals(mapOf("nativeSegwit" to 8), stored.privatePaykitHighestReservedReceiveIndexByAddressType)
        assertEquals(mapOf("nativeSegwit" to JsonPrimitive(9)), stored.onchainReceiveIndexes?.jsonObject?.toMap())
    }

    @Test
    fun `wallet backup keeps an index reserved for a contact above the paid one`() = test {
        val taproot = OnchainAccount(AddressType.P2TR)
        floorStore.update(0) { OnchainWalletFloors().paid(OnchainAccount(AddressType.P2WPKH), 8u).paid(taproot, 4u) }
        stubReservations(mapOf("nativeSegwit" to 12, "taproot" to 3))

        val reserved = uploadedWallet().privatePaykitHighestReservedReceiveIndexByAddressType

        assertEquals(mapOf("nativeSegwit" to 12, "taproot" to 4), reserved)
    }

    @Test
    fun `wallet backup holds the contact indexes alone while the paid ones are not known`() = test {
        stubReservations(mapOf("nativeSegwit" to 5))
        listOf(null, IOException("disk")).forEach {
            floorsError = it
            clearInvocations(vssBackupClient)
            val reserved = uploadedWallet().privatePaykitHighestReservedReceiveIndexByAddressType
            assertEquals(mapOf("nativeSegwit" to 5), reserved)
        }
    }

    @Test
    fun `a paid receive index marks the wallet backup`() = test {
        val statuses = MutableStateFlow(emptyMap<BackupCategory, BackupItemStatus>())
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        floorStore.update(0) { OnchainWalletFloors() }
        try {
            sut.startObservingBackups()
            runCurrent()
            floorStore.update(0) { it?.paid(OnchainAccount(AddressType.P2WPKH), 0u) }
            runCurrent()
            assertTrue(statuses.value.getValue(BackupCategory.WALLET).isRequired)
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `a released version and this one on one seed do not replace each other's receive address in turn`() = test {
        val segwit = OnchainAccount(AddressType.P2WPKH)
        var shown = 9u
        // This phone's ceilings, which a merge raises as the reservation store does
        var ceilings = emptyMap<String, Int>()
        whenever { privatePaykitAddressReservationRepo.restoredCeilings() }.thenAnswer { ceilings }
        whenever { privatePaykitAddressReservationRepo.backupSnapshot() }
            .doSuspendableAnswer { Result.success(ceilings) }
        whenever { privatePaykitAddressReservationRepo.mergeBackup(any(), any()) }.doSuspendableAnswer {
            ceilings = it.getArgument(0)
            Result.success(true)
        }
        whenever { walletRepo.replaceReusableReceiveAddress() }.doSuspendableAnswer {
            shown++
            Result.success(Unit)
        }
        // The client's rule takes the higher index of both copies, which is always the stored one here
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any()))
            .thenAnswer { it.getArgument<ByteArray>(2) }
        floorStore.update(0) { OnchainWalletFloors().paid(segwit, 8u).raise(segwit, shown) }

        // The released version merges this index, and writes its own copy, which knows no newer field
        val released = """{"createdAt": 1, "transfers": [],
            "privatePaykitHighestReservedReceiveIndexByAddressType": {"nativeSegwit": 8}}""".toByteArray()
        assertEquals(mapOf("nativeSegwit" to 8), uploadedWallet().privatePaykitHighestReservedReceiveIndexByAddressType)
        storeWalletCopy(released)
        repeat(4) {
            clearInvocations(vssBackupClient)
            val upload = uploadedWallet()
            runCurrent()
            assertEquals(mapOf("nativeSegwit" to 8), upload.privatePaykitHighestReservedReceiveIndexByAddressType)
            floorStore.update(0) { it?.raise(segwit, shown) }
        }

        // Once, for the address that was paid, and not again although a higher one is shown since
        assertEquals(10u, shown)
        verifyBlocking(walletRepo) { replaceReusableReceiveAddress() }
    }

    private fun stubReservations(reserved: Map<String, Int>) =
        whenever { privatePaykitAddressReservationRepo.backupSnapshot() }.thenReturn(Result.success(reserved))

    private suspend fun uploadedWallet(): WalletBackupV1 {
        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()
        val bytes = argumentCaptor<ByteArray>()
        verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), bytes.capture())
        return json.decodeFromString(bytes.lastValue.decodeToString())
    }

    private suspend fun stubStoredWallet(backup: String) {
        whenever(vssBackupClient.getObject(BackupCategory.WALLET.name))
            .thenReturn(Result.success(VssItem(BackupCategory.WALLET.name, backup.toByteArray(), 1)))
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
        whenever(onchainStarter.reconcileWithSettings()).thenAnswer { assertTrue(accountsWereRestored) }

        val result = sut.performFullRestoreFromLatestBackup()

        assertTrue(result.isSuccess)
        verifyBlocking(watchOnlyAccountRepo) { restore(listOf(account), allocationState) }
        verify(onchainStarter).reconcileWithSettings()
    }

    @Test
    fun `whatever way a restore ends, nothing inside of it asks the on-chain wallet, which is told after it`() = test {
        val ends = mapOf(
            "success" to null,
            "failure" to BackupRepoTestError("unreadable"),
            "cancelled" to CancellationException("cancelled"),
        )
        ends.forEach { (name, error) ->
            clearInvocations(privatePaykitAddressReservationRepo, onchainStarter)
            stubWalletBackup()
            whenever { transferDao.upsert(any<List<TransferEntity>>()) }.thenAnswer { error?.let { e -> throw e } }
            val restoringWhenTold = mutableListOf<Boolean>()
            whenever(onchainStarter.reconcileWithSettings()).thenAnswer {
                restoringWhenTold += sut.isRestoring.value
                Unit
            }

            val result = runCatching { sut.performFullRestoreFromLatestBackup().getOrThrow() }

            assertEquals(error == null, result.isSuccess, name)
            assertFalse(sut.isRestoring.value, name)
            assertFalse(sut.restoreInProgress.first(), name)
            assertEquals(listOf(false), restoringWhenTold, name)
            verifyBlocking(privatePaykitAddressReservationRepo, never()) { reconcileReservedIndexesWithLdk() }
        }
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

        runCurrent()
        assertTrue(result.isSuccess)
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.ACTIVITY.name), any()) }
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.METADATA.name), any()) }
    }

    @Test
    fun `the restore ends before a migrated backup is rewritten, and leaves it marked as owed`() = test {
        stubWalletBackup()
        stubActivityRestore()
        val statuses = MutableStateFlow(emptyMap<BackupCategory, BackupItemStatus>())
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        whenever { cacheStore.updateBackupStatus(any(), any()) }.thenAnswer {
            val category = it.getArgument<BackupCategory>(0)
            val change = it.getArgument<(BackupItemStatus) -> BackupItemStatus>(1)
            statuses.update { all -> all + (category to change(all[category] ?: BackupItemStatus())) }
        }
        val answer = CompletableDeferred<Result<VssItem>>()
        whenever { vssBackupClient.putObject(eq(BackupCategory.ACTIVITY.name), any()) }
            .doSuspendableAnswer { answer.await() }

        assertTrue(sut.performFullRestoreFromLatestBackup().isSuccess)

        assertFalse(sut.isRestoreInProgress())
        assertTrue(statuses.value.getValue(BackupCategory.ACTIVITY).isRequired)
        answer.complete(Result.failure(BackupRepoTestError("offline")))
        runCurrent()
        assertTrue(statuses.value.getValue(BackupCategory.ACTIVITY).isRequired)
    }

    @Test
    fun `a backup that is not read in time fails the restore and never counts as none stored`() = test {
        for (category in listOf(BackupCategory.WALLET, BackupCategory.METADATA, BackupCategory.ACTIVITY)) {
            stubWalletBackup()
            stubActivityRestore()
            stubMetadataRestore()
            whenever { vssBackupClient.getObject(category.name) }.thenReturn(Result.failure(VssReadTimedOut(1.seconds)))

            val result = sut.performFullRestoreFromLatestBackup()

            assertIs<VssReadTimedOut>(result.exceptionOrNull(), category.name)
        }
    }

    @Test
    fun `each try after a time-out gives VSS twice the time, up to 240 seconds, and a success starts over`() = test {
        stubWalletBackup()
        val limits = mutableListOf<Duration?>()
        whenever { vssBackupClient.getObject(BackupCategory.METADATA.name) }.doSuspendableAnswer {
            limits += currentCoroutineContext()[VssReadLimit]?.limit
            if (limits.size <= 4) Result.failure(VssReadTimedOut(1.seconds)) else Result.success(null)
        }

        repeat(4) { assertTrue(sut.performFullRestoreFromLatestBackup().isFailure) }
        repeat(2) { assertTrue(sut.performFullRestoreFromLatestBackup().isSuccess) }

        assertEquals(listOf(60, 120, 240, 240, 240, 60).map { it.seconds }, limits.toList())
    }

    @Test
    fun `an error other than a time-out does not lengthen the wait for VSS`() = test {
        val limits = mutableListOf<Duration?>()
        whenever { vssBackupClient.getObject(BackupCategory.WALLET.name) }.doSuspendableAnswer {
            limits += currentCoroutineContext()[VssReadLimit]?.limit
            Result.failure(BackupRepoTestError("offline"))
        }

        repeat(2) { assertTrue(sut.performFullRestoreFromLatestBackup().isFailure) }

        assertEquals(setOf<Duration?>(60.seconds), limits.toSet())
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
        whenever { pubkyRepo.snapshotContactProfileOverrides() }.thenReturn(Result.success(null))
        val dataCaptor = argumentCaptor<ByteArray>()

        sut.triggerBackup(BackupCategory.METADATA)

        verifyBlocking(vssBackupClient) {
            putObject(eq(BackupCategory.METADATA.name), dataCaptor.capture())
        }
        val payload = json.decodeFromString<MetadataBackupV1>(dataCaptor.firstValue.decodeToString())
        assertEquals(listOf(preActivityMetadata(), hardwareTagMetadata), payload.tagMetadata)
    }

    @Test
    fun `a metadata write backs up activities first when a merged row goes before the snapshot`() = test {
        stubMetadataBackupReads()
        stubActivityBackupReads()
        stubHeldTagRows(emptySet())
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
        assertEquals(emptySet(), heldTagRows())
    }

    @Test
    fun `a metadata write uploads the tags a merge of another device's copy brought in`() = test {
        stubMetadataBackupReads()
        stubActivityBackupReads()
        stubHeldTagRows(emptySet())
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
        stubHeldTagRows(listOf(preActivityMetadata()).tagRowIds())
        whenever(preActivityMetadataRepo.getAllPreActivityMetadata()).thenReturn(Result.success(emptyList()))

        assertTrue(sut.triggerBackup(BackupCategory.METADATA).isSuccess)

        inOrder(vssBackupClient) {
            verify(vssBackupClient).putObject(eq(BackupCategory.ACTIVITY.name), any())
            verify(vssBackupClient).putObject(eq(BackupCategory.METADATA.name), any())
        }
        assertEquals(emptySet(), heldTagRows())
    }

    @Test
    fun `a metadata write that keeps every held row backs up no activities`() = test {
        stubMetadataBackupReads()
        val held = listOf(preActivityMetadata()).tagRowIds()
        stubHeldTagRows(held)

        assertTrue(sut.triggerBackup(BackupCategory.METADATA).isSuccess)

        verify(vssBackupClient, never()).putObject(eq(BackupCategory.ACTIVITY.name), any())
        verify(vssBackupClient).putObject(eq(BackupCategory.METADATA.name), any())
        assertEquals(held, heldTagRows())
    }

    @Test
    fun `a metadata write backs up activities first when the held rows are unknown`() = test {
        stubMetadataBackupReads()
        stubActivityBackupReads()
        stubHeldTagRows(null)

        assertTrue(sut.triggerBackup(BackupCategory.METADATA).isSuccess)

        inOrder(vssBackupClient) {
            verify(vssBackupClient).putObject(eq(BackupCategory.ACTIVITY.name), any())
            verify(vssBackupClient).putObject(eq(BackupCategory.METADATA.name), any())
        }
        assertEquals(listOf(preActivityMetadata()).tagRowIds(), heldTagRows())
    }

    @Test
    fun `a metadata write keeps the stored rows when the activity backup fails`() = test {
        stubMetadataBackupReads()
        stubHeldTagRows(null)
        whenever(activityRepo.getBackupSnapshot()).thenReturn(Result.failure(BackupRepoTestError("activities")))

        assertTrue(sut.triggerBackup(BackupCategory.METADATA).isFailure)

        verify(vssBackupClient, never()).putObject(eq(BackupCategory.METADATA.name), any())
        assertNull(heldTagRows())
    }

    @Test
    fun `the startup merge holds the stored tag rows and backs up no activities`() = test {
        stubBackupObservers()
        stubActivityBackupReads()
        stubHeldTagRows(emptySet())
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
            assertEquals(listOf(preActivityMetadata()).tagRowIds(), heldTagRows())
            verify(vssBackupClient, never()).putObject(eq(BackupCategory.ACTIVITY.name), any())
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `the startup merge applies the cache fields and names the rules merge, and no send holds`() = test {
        stubBackupObservers()
        stubActivityBackupReads()
        stubHeldTagRows(emptySet())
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
        stubHeldTagRows(emptySet())
        whenever { privatePaykitAddressReservationRepo.mergeBackup(any(), any()) }.thenReturn(Result.success(true))
        whenever { walletRepo.replaceReusableReceiveAddress() }.thenReturn(Result.success(Unit))
        val exit = TransferEntity(id = "exit", type = TransferType.SPARK_EXIT, amountSats = 2000, createdAt = 1)
        val stored = walletCopy(transfers = listOf(exit))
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
                    mergeBackup(mapOf("nativeSegwit" to 9), emptySet())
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
        stubHeldTagRows(emptySet())
        var raised = false
        whenever { privatePaykitAddressReservationRepo.mergeBackup(any(), any()) }.thenAnswer {
            raised = true
            Result.success(true)
        }
        whenever { walletRepo.replaceReusableReceiveAddress() }.thenReturn(Result.success(Unit))
        val read = CompletableDeferred<Unit>()
        val stored = walletCopy(transfers = emptyList())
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
        stubHeldTagRows(emptySet())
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
        stubHeldTagRows(emptySet())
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
        stubHeldTagRows(emptySet())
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
        stubHeldTagRows(emptySet())
        var raised = false
        whenever { privatePaykitAddressReservationRepo.mergeBackup(any(), any()) }.thenAnswer {
            raised = true
            Result.success(true)
        }
        whenever { walletRepo.replaceReusableReceiveAddress() }.thenReturn(Result.success(Unit))
        whenever { vssBackupClient.mergeStored(eq(BackupCategory.ACTIVITY.name), any(), any()) }
            .thenReturn(Result.failure(AppError("read failed")))
        val read = CompletableDeferred<Unit>()
        val stored = walletCopy(transfers = emptyList())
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
        stubHeldTagRows(emptySet())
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
        stubHeldTagRows(emptySet())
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
        stubHeldTagRows(null)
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

            assertEquals(listOf(preActivityMetadata()).tagRowIds(), heldTagRows())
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
        stubHeldTagRows(emptySet())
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
            assertEquals(emptySet(), heldTagRows())
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `the startup merge reads activities again after metadata`() = test {
        stubBackupObservers()
        stubActivityBackupReads()
        stubHeldTagRows(emptySet())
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
        stubHeldTagRows(emptySet())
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

            assertEquals(listOf(own).tagRowIds(), heldTagRows())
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
            backupStatuses = mapOf(BackupCategory.METADATA to BackupItemStatus(heldTagRowIds = setOf("bitkit/p1"))),
        )

        assertNull(cache.withoutPaymentDetails().backupStatuses[BackupCategory.METADATA]?.heldTagRowIds)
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
        listOf("getObject", "listKeyVersions").forEach {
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
        stubHeldTagRows(emptySet())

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
    fun `migration rewrite uploads once the caller ends the restore`() = test {
        stubWalletBackup()
        stubActivityRestore()
        sut.setRestorePending(true)

        assertTrue(sut.performFullRestoreFromLatestBackup().isSuccess)
        runCurrent()
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.ACTIVITY.name), any())

        sut.setRestorePending(false)
        runCurrent()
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
        whenever(lightningRepo.newAddressInfoForType(any(), any()))
            .thenReturn(Result.success(OnchainAddress("bcrt1qreceive", 0u, OnchainKeychain.RECEIVE)))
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
    )

    private fun stubMetadataBackupReads() {
        whenever { preActivityMetadataRepo.getAllPreActivityMetadata() }
            .thenReturn(Result.success(listOf(preActivityMetadata())))
        whenever { activityRepo.getHardwareTagsAsPreActivityMetadata() }.thenReturn(Result.success(emptyList()))
        whenever { pubkyRepo.snapshotSessionBackupState() }.thenReturn(Result.success(null))
        whenever { pubkyRepo.snapshotContactProfileOverrides() }.thenReturn(Result.success(null))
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
        whenever { pubkyRepo.restoreContactProfileOverrides(anyOrNull()) }.thenReturn(Result.success(Unit))
        // Read back by the rewrite through getMetadataBackupPayload().
        whenever { preActivityMetadataRepo.getAllPreActivityMetadata() }
            .thenReturn(Result.success(restorableMetadata))
        whenever { activityRepo.getHardwareTagsAsPreActivityMetadata() }.thenReturn(Result.success(emptyList()))
        whenever { pubkyRepo.snapshotSessionBackupState() }.thenReturn(Result.success(null))
        whenever { pubkyRepo.snapshotContactProfileOverrides() }.thenReturn(Result.success(null))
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
        droppedJadeWalletIds: List<String>? = null,
        hwWalletRenames: Map<String, HwWalletRename>? = null,
    ) = json.encodeToString(
        MetadataBackupV1(
            createdAt = 123,
            tagMetadata = metadata,
            cache = cache,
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

    private fun stubHeldTagRows(held: Set<String>?) {
        cacheData.update {
            it.copy(backupStatuses = mapOf(BackupCategory.METADATA to BackupItemStatus(heldTagRowIds = held)))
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

    private fun heldTagRows() = cacheData.value.backupStatuses[BackupCategory.METADATA]?.heldTagRowIds

    /** Metadata merges past the stored activity copy [activityRead] gives, and the merge runs again later. */
    private suspend fun TestScope.assertStartupMergeGoesPastActivities(activityRead: Result<VssItem?>) {
        stubBackupObservers()
        stubActivityBackupReads()
        stubHeldTagRows(emptySet())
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
        paykitSdkBackupState: String? = null,
        watchOnlyAccounts: List<WatchOnlyAccountRecord>? = null,
        watchOnlyAccountAllocationState: WatchOnlyAccountAllocationState? = null,
        paykitPaymentState: PaykitPaymentStateBackup? = null,
        usdtWallet: String? = null,
    ) {
        val walletBackup = WalletBackupV1(
            createdAt = 123,
            transfers = emptyList(),
            privatePaykitHighestReservedReceiveIndexByAddressType = mapOf("nativeSegwit" to 5),
            paykitSdkBackupState = paykitSdkBackupState,
            watchOnlyAccounts = watchOnlyAccounts,
            watchOnlyAccountAllocationState = watchOnlyAccountAllocationState,
            paykitPaymentState = paykitPaymentState,
            usdtWallet = usdtWallet,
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

    /** A restore is owed, the server has no backup, and [held] waits for its upload since long. */
    private suspend fun TestScope.stubHeldBackups(
        held: List<BackupCategory>,
    ): MutableStateFlow<Map<BackupCategory, BackupItemStatus>> {
        val startedAt = currentTime
        whenever(clock.now()).thenAnswer { Instant.fromEpochMilliseconds(3_000 + currentTime - startedAt) }
        whenever(context.getString(R.string.settings__backup__failed_title)).thenReturn("Backup failed")
        whenever(context.getString(R.string.settings__backup__failed_message)).thenReturn("Retrying")
        stubPublicAddressRestore("bcrt1qpublic")
        whenever { vssBackupClient.getObject(any()) }.thenReturn(Result.success(null))
        keychain.upsertString(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name, "")
        val statuses = MutableStateFlow(held.associateWith { BackupItemStatus(synced = 1_000, required = 2_000) })
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        whenever { cacheStore.updateBackupStatus(any(), any()) }.thenAnswer {
            val category = it.getArgument<BackupCategory>(0)
            val transform = it.getArgument<(BackupItemStatus) -> BackupItemStatus>(1)
            statuses.update { all -> all + (category to transform(all[category] ?: BackupItemStatus())) }
        }
        stubBackupObservers()
        whenever(sparkRepo.exitBackup())
            .thenReturn(Result.success(SparkExitBackupV1(createdAt = 1_000, network = "regtest", exitState = "state")))
        return statuses
    }

    private fun stubBackupObservers() {
        whenever { transferDao.observeAll() }.thenReturn(MutableStateFlow(emptyList()))
        whenever(blocktankRepo.blocktankState).thenReturn(MutableStateFlow(BlocktankState()))
        whenever(activityRepo.activitiesChanged).thenReturn(MutableStateFlow(0L))
        whenever(activityRepo.activityTagsChanged).thenReturn(MutableStateFlow(0L))
        whenever(pubkyRepo.backupStateVersion).thenReturn(MutableStateFlow(0L))
        whenever(paykitSdkService.backupStateVersion).thenReturn(MutableStateFlow(0L))
        whenever(privatePaykitRepo.backupStateVersion).thenReturn(MutableStateFlow(0L))
        whenever(privatePaykitAddressReservationRepo.backupStateVersion).thenReturn(MutableStateFlow(0L))
        whenever(paykitPaymentProofStore.backupStateVersion).thenReturn(MutableStateFlow(0L))
        whenever(paykitPresentationStore.backupStateVersion).thenReturn(MutableStateFlow(0L))
        whenever(paykitAllowanceStore.backupStateVersion).thenReturn(MutableStateFlow(0L))
        whenever(paykitOutboundDeliveryStore.backupStateVersion).thenReturn(MutableStateFlow(0L))
        whenever(preActivityMetadataRepo.preActivityMetadataChanged).thenReturn(MutableStateFlow(0L))
    }

    @Test
    fun `native restore gate survives malformed connection correction`() = test {
        whenever(keychain.loadString(WalletConnectionRecovery.KEY, 0)).thenReturn("malformed")
        assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
        verify(keychain).upsertString(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name, "")
        verify(vssBackupClient, never()).getObject(any())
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

    @Test
    fun `restore brings back each identity's sent receipts`() = test {
        val sent = mapOf("pubky" + "y".repeat(52) to setOf("receipt-1"))
        stubWalletBackup(
            paykitPaymentState = PaykitPaymentStateBackup(
                subscriptions = emptyMap(),
                pendingProofs = emptyList(),
                sentReceipts = sent,
            ),
        )

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        verify(paykitOutboundDeliveryStore).restoreBackup(sent)
    }
    private fun walletCopy(
        transfers: List<TransferEntity>,
        allowances: Map<String, PaykitAllowanceStateBackup>? = null,
    ) = json.encodeToString(
        WalletBackupV1(
            createdAt = 1,
            transfers = transfers,
            paykitPaymentState = PaykitPaymentStateBackup(
                subscriptions = emptyMap(),
                pendingProofs = emptyList(),
                allowances = allowances,
            ),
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
            pendingLightningMessages = mapOf(id to id),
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
            sparkSentDeposits = mapOf(id to SparkSentDeposit(amountSats = 1uL, sentAt = 1)),
            heldUsdtSends = mapOf(id to id),
        )

        assertFalse(id in jsonLogOf(cache.withoutPaymentDetails()))
    }

    private class BackupRepoTestError(message: String) : AppError(message)

    private companion object {
        const val HARDWARE_WALLET_ID = "trezor:abc123"

        /** Past the 10 minute restore gate, counted from the 1 000 ms the clock starts at. */
        const val RESTORE_GATE_EXPIRED_AT = 700_000L

        /** Core-owned slices as written before `walletId` existed. */
        const val LEGACY_ACTIVITIES_JSON = "[]"
        const val LEGACY_TAGS_JSON = """[{"activityId":"a1","tags":["coffee"]}]"""

        /** The startup merge's first retry delay. */
        val STARTUP_MERGE_RETRY = 10.seconds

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
    fun `legacy USDT restore gate precedes malformed connection correction`() = test {
        whenever(keychain.exists(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
        whenever(keychain.loadString(WalletConnectionRecovery.KEY, 0)).thenReturn("malformed")
        assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
        verify(keychain, never()).delete(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name)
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
        paykitSdkService = paykitSdkService,
        privatePaykitRepo = Provider { privatePaykitRepo },
        privatePaykitAddressReservationRepo = Provider { reservationRepo },
        paykitPaymentProofRepo = Provider { paykitPaymentProofRepo },
        paykitUsdtPaymentRepo = Provider { paykitUsdtPaymentRepo },
        usdtRepo = Provider { usdtRepo },
        paykitPaymentProofStore = paykitPaymentProofStore,
        paykitPaymentRequestRepo = Provider { paykitPaymentRequestRepo },
        paykitPresentationStore = paykitPresentationStore,
        paykitAllowanceStore = paykitAllowanceStore,
        paykitAllowanceExecutor = Provider { paykitAllowanceExecutor },
        paykitOutboundDeliveryStore = paykitOutboundDeliveryStore,
        keychain = keychain,
        onchainSendAttemptStore = onchainSendAttemptStore,
        lightningRepo = Provider { lightningRepo },
        transferRepo = Provider { transferRepo },
        sparkRepo = sparkRepo,
        vssStoreIdProvider = vssStoreIdProvider,
        preActivityMetadataRepo = preActivityMetadataRepo,
        clock = clock,
        db = db,
        connectionRecovery = connectionRecoveryFixture(settingsStore, keychain, vssClients),
        vssClients = vssClients,
        walletRepo = Provider { walletRepo },
        onchainStarter = { onchainStarter },
        onchainRevealFloorStore = floorStore,
    )
}
