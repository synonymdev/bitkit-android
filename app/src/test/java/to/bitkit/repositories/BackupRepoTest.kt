package to.bitkit.repositories

import android.content.Context
import com.synonym.bitkitcore.ActivityTags
import com.synonym.bitkitcore.PreActivityMetadata
import com.synonym.vssclient.VssException
import com.synonym.vssclient.VssItem
import com.synonym.vssclient.VssMergeException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
import to.bitkit.data.HwWalletStore
import to.bitkit.data.PaykitSwapHold
import to.bitkit.data.PrivatePaykitReservationData
import to.bitkit.data.PrivatePaykitReservationStore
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
import to.bitkit.data.backup.PaykitWalletBackupRecord
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.backup.UsdtRecoveryBackupStore
import to.bitkit.data.backup.UsdtRecoveryBackupV1
import to.bitkit.data.backup.VssBackupClient
import to.bitkit.data.backup.VssBackupClientLdk
import to.bitkit.data.backup.VssMergeConflict
import to.bitkit.data.dao.TransferDao
import to.bitkit.data.entities.TransferEntity
import to.bitkit.data.keychain.Keychain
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
import to.bitkit.models.PaykitLegacyBackup
import to.bitkit.models.PaykitPaymentStateBackup
import to.bitkit.models.PaykitWalletBackup
import to.bitkit.models.PubkySessionBackupKind
import to.bitkit.models.PubkySessionBackupV1
import to.bitkit.models.SettingsBackupV1
import to.bitkit.models.SparkExitBackupV1
import to.bitkit.models.SparkExitEarlierAddressBackupV1
import to.bitkit.models.TransportType
import to.bitkit.models.WalletBackupV1
import to.bitkit.models.WalletScope
import to.bitkit.models.WatchOnlyAccountRecord
import to.bitkit.models.WatchOnlyAccountSetupState
import to.bitkit.models.WidgetsBackupV1
import to.bitkit.models.tagRowIds
import to.bitkit.services.ActivityBackupSnapshot
import to.bitkit.services.AddressDerivationInfo
import to.bitkit.services.LightningService
import to.bitkit.services.PreActivityMetadataMerge
import to.bitkit.services.SparkError
import to.bitkit.services.paykit.PaykitOutcomeRank
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.connectionRecoveryFixture
import to.bitkit.utils.AppError
import to.bitkit.utils.jsonLogOf
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.inject.Provider
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
    private val keychain = mock<Keychain>()
    private val onchainSendAttemptStore = mock<OnchainSendAttemptStore>()
    private val privatePaykitAddressReservationRepo = mock<PrivatePaykitAddressReservationRepo>()
    private val paykitLegacyBackupStore = mock<PaykitLegacyBackupStore>()
    private val paykitWalletBackupStore = mock<PaykitWalletBackupStore>()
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
        AppCacheData(backupStatuses = mapOf(BackupCategory.METADATA to BackupItemStatus(heldTagRowIds = emptySet())))
    )
    private val settingsData = MutableStateFlow(SettingsData())
    private val widgetsData = MutableStateFlow(WidgetsData())
    private val hwWalletData = MutableStateFlow(HwWalletData())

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
        whenever(db.transferDao()).thenReturn(transferDao)
        whenever(db.configDao()).thenReturn(mock())
        whenever(db.configDao().getAll()).thenReturn(MutableStateFlow(listOf(to.bitkit.data.entities.ConfigEntity())))
        whenever(pubkyRepo.publicKey).thenReturn(MutableStateFlow(null))
        whenever(onchainSendAttemptStore.backupStateVersion).thenReturn(MutableStateFlow(0L))
        whenever(paykitWalletService.backupVersion).thenReturn(MutableStateFlow(0L))
        whenever(onchainSendAttemptStore.backupSnapshot(eq(0), any())).doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(1).invoke()
            onchainSendAttemptStore.backupSnapshot(0)
        }
        whenever { transferDao.upsert(any<List<TransferEntity>>()) }.thenReturn(Unit)
        whenever { cacheStore.updateBackupStatus(any(), any()) }.thenReturn(Unit)
        whenever { cacheStore.update(any()) }.thenReturn(Unit)
        whenever(cacheStore.data).thenReturn(cacheData)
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
        whenever { hwWalletStore.restoreNames(any()) }.thenReturn(Unit)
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
        whenever { vssBackupClient.setupWithRetry(any(), any(), any()) }.thenReturn(Result.success(Unit))
        whenever { vssBackupClient.setup(any()) }.thenReturn(Result.success(Unit))
        whenever { vssBackupClientLdk.setup() }.thenReturn(Result.success(Unit))
        whenever { transferDao.getAll() }.thenReturn(emptyList())
        whenever(usdtRepo.state).thenReturn(MutableStateFlow(UsdtWalletState()))

        whenever(privatePaykitAddressReservationRepo.preparePublicAddressRestore()).thenReturn(false)
        whenever { privatePaykitAddressReservationRepo.restoreBackup(anyOrNull(), any()) }
            .thenReturn(Result.success(Unit))
        whenever { privatePaykitAddressReservationRepo.quarantinedPublicAddressesSnapshot() }.thenReturn(emptySet())
        whenever { privatePaykitAddressReservationRepo.backupSnapshot() }.thenReturn(Result.success(null))
        whenever(privatePaykitAddressReservationRepo.backupStateVersion).thenReturn(MutableStateFlow(0L))
        whenever {
            privatePaykitAddressReservationRepo.reconcileReservedIndexesWithLdk()
        }.thenReturn(Result.success(Unit))
        whenever(paykitLegacyBackupStore.load()).thenReturn(PaykitLegacyBackup())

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
    fun `the latest backup time skips the spark exit data`() {
        assertFalse(BackupCategory.SPARK_EXIT in BackupRepo.LATEST_BACKUP_TIME_CATEGORIES)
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
            sut = createSut(ioDispatcher = ioDispatcher)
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
            whenever(cacheStore.updateBackupStatus(eq(category), any())).doSuspendableAnswer {
                val transform = it.getArgument<(BackupItemStatus) -> BackupItemStatus>(1)
                val updated = transform(statuses.value.getValue(category))
                if (!updated.running) {
                    statusWriteStarted.complete(Unit)
                    finishStatusWrite.await()
                }
                statuses.update { current -> current + (category to updated) }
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
    fun `a paykit wallet change made before the observers start is backed up`() = test {
        whenever(paykitWalletService.backupVersion).thenReturn(MutableStateFlow(2L))
        val statuses = MutableStateFlow(emptyMap<BackupCategory, BackupItemStatus>())
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()

        try {
            sut.startObservingBackups()
            runCurrent()

            assertTrue(checkNotNull(statuses.value[BackupCategory.WALLET]).required > 0)
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `a paykit wallet change a restore held is backed up once the restore ends`() = test {
        val version = MutableStateFlow(0L)
        whenever(paykitWalletService.backupVersion).thenReturn(version)
        val statuses = MutableStateFlow(emptyMap<BackupCategory, BackupItemStatus>())
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()

        try {
            sut.startObservingBackups()
            runCurrent()
            sut.setRestorePending(true)
            version.value = 1L
            runCurrent()
            assertEquals(0L, statuses.value[BackupCategory.WALLET]?.required ?: 0L)

            sut.setRestorePending(false)
            runCurrent()

            assertTrue(checkNotNull(statuses.value[BackupCategory.WALLET]).required > 0)
        } finally {
            sut.stopObservingBackups()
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

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertNotNull(cacheData.value.sparkHistoryUnseededSince)
        assertNotNull(cacheData.value.ldkHistoryUnseededSince)
        assertNotNull(cacheData.value.sparkRestoredAt)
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
        whenever { pubkyRepo.snapshotContactProfileOverrides() }.thenReturn(Result.success(null))
        whenever { pubkyRepo.snapshotRingContacts() }.thenReturn(Result.success(null))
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
    fun `metadata restore keeps the stored names when the envelope carries none`() = test {
        stubMetadataRestore(envelope = metadataEnvelope(metadata = listOf(preActivityMetadata())))

        sut.performFullRestoreFromLatestBackup()

        // An envelope written before this field must not clear what this wallet already holds.
        verifyBlocking(hwWalletStore) { restoreNames(emptyMap()) }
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
        assertTrue(VssException.UnknownException("timeout").isTemporaryBackupFailure())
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
        whenever { pubkyRepo.snapshotContactProfileOverrides() }.thenReturn(Result.success(null))
        whenever { pubkyRepo.snapshotRingContacts() }.thenReturn(Result.success(null))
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
        whenever { pubkyRepo.restoreRingContacts(anyOrNull()) }.thenReturn(Result.success(Unit))
        // Read back by the rewrite through getMetadataBackupPayload().
        whenever { preActivityMetadataRepo.getAllPreActivityMetadata() }
            .thenReturn(Result.success(restorableMetadata))
        whenever { activityRepo.getHardwareTagsAsPreActivityMetadata() }.thenReturn(Result.success(emptyList()))
        whenever { pubkyRepo.snapshotSessionBackupState() }.thenReturn(Result.success(null))
        whenever { pubkyRepo.snapshotContactProfileOverrides() }.thenReturn(Result.success(null))
        whenever { pubkyRepo.snapshotRingContacts() }.thenReturn(Result.success(null))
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
    ) = json.encodeToString(
        MetadataBackupV1(
            createdAt = 123,
            tagMetadata = metadata,
            cache = cache,
            pubkyRingContacts = pubkyRingContacts,
            hwWalletNames = hwWalletNames,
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
        watchOnlyAccounts: List<WatchOnlyAccountRecord>? = null,
        watchOnlyAccountAllocationState: WatchOnlyAccountAllocationState? = null,
        paykitPaymentState: PaykitPaymentStateBackup? = null,
        usdtWallet: String? = null,
    ) {
        val walletBackup = WalletBackupV1(
            createdAt = 123,
            transfers = emptyList(),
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
        whenever { cacheStore.updateBackupStatus(any(), any()) }.doSuspendableAnswer {
            val category = it.getArgument<BackupCategory>(0)
            val transform = it.getArgument<(BackupItemStatus) -> BackupItemStatus>(1)
            if (category == BackupCategory.WALLET && !allowWalletClear.isCompleted) {
                onWalletClearDelayed()
                allowWalletClear.await()
            }
            backupStatuses.update { statuses ->
                val currentStatus = statuses[category] ?: BackupItemStatus()
                statuses + (category to transform(currentStatus))
            }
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

    private fun createSut(
        reservationRepo: PrivatePaykitAddressReservationRepo = privatePaykitAddressReservationRepo,
        ioDispatcher: CoroutineDispatcher = testDispatcher,
    ) = BackupRepo(
        context = context,
        ioDispatcher = ioDispatcher,
        cacheStore = cacheStore,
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
        keychain = keychain,
        onchainSendAttemptStore = onchainSendAttemptStore,
        privatePaykitAddressReservationRepo = Provider { reservationRepo },
        paykitLegacyBackupStore = paykitLegacyBackupStore,
        paykitWalletBackupStore = paykitWalletBackupStore,
        paykitWalletService = Provider { paykitWalletService },
        lightningRepo = Provider { lightningRepo },
        sparkRepo = sparkRepo,
        vssStoreIdProvider = vssStoreIdProvider,
        preActivityMetadataRepo = preActivityMetadataRepo,
        lightningService = lightningService,
        clock = clock,
        db = db,
        connectionRecovery = connectionRecoveryFixture(settingsStore, keychain),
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
            pendingLightningMessages = mapOf(id to id),
            paykitSwapHolds = mapOf(id to PaykitSwapHold(deliveredSats = 1uL, note = id)),
            paykitRequestNotes = mapOf(id to id),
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
        const val RING_IDENTITY = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        const val RING_CONTACT = "pubky1rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"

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
    fun `wallet backup captures transfer completed before locked attempt snapshot`() = test {
        val transfer = TransferEntity(
            id = "original-transfer",
            type = to.bitkit.models.TransferType.TO_SPENDING,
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
    fun `wallet backup takes the open Paykit wallet's backup and carries the last one while it is closed`() = test {
        stubWalletBackup()
        val carried = PaykitWalletBackup(appId = "aa", state = "b2xk")
        val fresh = PaykitWalletBackup(appId = "aa", state = "bmV3", outcomes = mapOf("a1" to PaykitOutcomeRank.PAID))
        whenever(paykitLegacyBackupStore.load()).thenReturn(PaykitLegacyBackup())
        whenever(paykitWalletBackupStore.load()).thenReturn(PaykitWalletBackupRecord(carried))
        whenever { paykitWalletService.backup() }.thenReturn(null, fresh)

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()
        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        val data = argumentCaptor<ByteArray>()
        verifyBlocking(vssBackupClient, times(2)) { putObject(eq(BackupCategory.WALLET.name), data.capture()) }
        val payloads = data.allValues.map { json.decodeFromString<WalletBackupV1>(it.decodeToString()) }
        assertEquals(listOf(carried, fresh), payloads.map { it.paykitWallet })
        verifyBlocking(paykitWalletBackupStore) { save(PaykitWalletBackupRecord(fresh)) }
    }

    @Test
    fun `wallet backup with the Paykit wallet closed and none kept carries the stored one`() = test {
        stubWalletBackup()
        val stored = PaykitWalletBackup(appId = "aa", state = "b2xk")
        whenever(paykitLegacyBackupStore.load()).thenReturn(PaykitLegacyBackup())
        whenever(paykitWalletBackupStore.load()).thenReturn(null)
        whenever { paykitWalletService.backup() }.thenReturn(null)
        val remote = json.encodeToString(WalletBackupV1(createdAt = 1, transfers = emptyList(), paykitWallet = stored))
        whenever { vssBackupClient.getObject(BackupCategory.WALLET.name) }.thenReturn(
            Result.success(VssItem(key = BackupCategory.WALLET.name, value = remote.toByteArray(), version = 1))
        )

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        val data = argumentCaptor<ByteArray>()
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.WALLET.name), data.capture()) }
        assertEquals(stored, json.decodeFromString<WalletBackupV1>(data.firstValue.decodeToString()).paykitWallet)
        verifyBlocking(paykitWalletBackupStore) { save(PaykitWalletBackupRecord(stored)) }
    }

    @Test
    fun `a wipe during the open Paykit wallet's backup keeps it out of the keychain`() = test {
        stubWalletBackup()
        val fresh = PaykitWalletBackup(appId = "aa", state = "bmV3")
        whenever(paykitLegacyBackupStore.load()).thenReturn(PaykitLegacyBackup())
        whenever(paykitWalletBackupStore.load()).thenReturn(null)
        whenever { paykitWalletService.backup() }.doSuspendableAnswer {
            sut.setWiping(true)
            fresh
        }

        assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)

        verifyBlocking(paykitWalletBackupStore, never()) { save(any()) }
    }

    @Test
    fun `a wipe during the stored Paykit backup's fetch keeps it out of the keychain`() = test {
        stubWalletBackup()
        val stored = PaykitWalletBackup(appId = "aa", state = "b2xk")
        whenever(paykitLegacyBackupStore.load()).thenReturn(PaykitLegacyBackup())
        whenever(paykitWalletBackupStore.load()).thenReturn(null)
        whenever { paykitWalletService.backup() }.thenReturn(null)
        val remote = json.encodeToString(WalletBackupV1(createdAt = 1, transfers = emptyList(), paykitWallet = stored))
        whenever { vssBackupClient.getObject(BackupCategory.WALLET.name) }.doSuspendableAnswer {
            sut.setWiping(true)
            Result.success(VssItem(key = BackupCategory.WALLET.name, value = remote.toByteArray(), version = 1))
        }

        assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)

        verifyBlocking(paykitWalletBackupStore, never()) { save(any()) }
        verifyBlocking(paykitWalletBackupStore, never()) { markNoneStored() }
    }

    @Test
    fun `wallet backup with no Paykit backup in the stored upload reads it only once`() = test {
        stubWalletBackup()
        var isNoneStored = false
        whenever(paykitLegacyBackupStore.load()).thenReturn(PaykitLegacyBackup())
        whenever(paykitWalletBackupStore.load()).thenReturn(null)
        whenever(paykitWalletBackupStore.isNoneStored()).thenAnswer { isNoneStored }
        whenever { paykitWalletBackupStore.markNoneStored() }.thenAnswer {
            isNoneStored = true
            Unit
        }
        whenever { paykitWalletService.backup() }.thenReturn(null)

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()
        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        verifyBlocking(paykitWalletBackupStore, times(1)) { markNoneStored() }
    }

    @Test
    fun `a failed read of the open Paykit wallet fails the upload`() = test {
        stubWalletBackup()
        whenever(paykitLegacyBackupStore.load()).thenReturn(PaykitLegacyBackup())
        whenever(paykitWalletBackupStore.load()).thenReturn(null)
        whenever { paykitWalletService.backup() }.thenAnswer { throw BackupRepoTestError("store busy") }

        assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)

        verifyBlocking(vssBackupClient, never()) { putObject(eq(BackupCategory.WALLET.name), any()) }
    }

    @Test
    fun `wallet backup carries a Paykit backup whose restore still waits`() = test {
        stubWalletBackup()
        val waiting = PaykitWalletBackup(appId = "aa", state = "b2xk")
        whenever(paykitLegacyBackupStore.load()).thenReturn(PaykitLegacyBackup())
        whenever(paykitWalletBackupStore.load()).thenReturn(PaykitWalletBackupRecord(waiting, restorePending = true))

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        val data = argumentCaptor<ByteArray>()
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.WALLET.name), data.capture()) }
        assertEquals(waiting, json.decodeFromString<WalletBackupV1>(data.firstValue.decodeToString()).paykitWallet)
        verifyBlocking(paykitWalletService, never()) { backup() }
    }

    @Test
    fun `restore parks the Paykit wallet backup until the user answers`() = test {
        stubPublicAddressRestore("bcrt1qpublic")
        val backup = PaykitWalletBackup(
            appId = "aa",
            state = "b2xk",
            outcomes = mapOf("a1" to PaykitOutcomeRank.FAILED),
        )
        stubRestoreEnvelope(
            BackupCategory.WALLET,
            json.encodeToString(WalletBackupV1(createdAt = 123, transfers = emptyList(), paykitWallet = backup)),
        )

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        verifyBlocking(paykitWalletBackupStore) { save(PaykitWalletBackupRecord(backup, restorePending = true)) }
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
        sut = createSut(createReservationRepo(reservationStore))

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

        sut = createSut(createReservationRepo(reservationStore))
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

        sut = createSut(createReservationRepo(reservationStore))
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
        sut = createSut(createReservationRepo(reservationStore))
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

        sut = createSut(createReservationRepo(reservationStore))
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
    fun `full restore should fail when private Paykit reserved indexes fail to reconcile`() = test {
        stubWalletBackup()
        whenever { privatePaykitAddressReservationRepo.reconcileReservedIndexesWithLdk() }
            .thenReturn(Result.failure(BackupRepoTestError("reconcile failed")))

        val result = sut.performFullRestoreFromLatestBackup()

        assertTrue(result.isFailure)
        verify(settingsStore, never()).update(any())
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
        sut = createSut(restartedReservations)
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
        sut = createSut(createReservationRepo(reservationStore))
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
}
