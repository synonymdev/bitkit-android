package to.bitkit.onchain

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.google.android.gms.tasks.Task
import com.google.firebase.installations.FirebaseInstallations
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoMoreInteractions
import org.mockito.kotlin.whenever
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.WatchOnlyAccountStore
import to.bitkit.data.backup.VssClientCoordinator
import to.bitkit.data.keychain.Keychain
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.ContactPaymentSettingsRepo
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.PrivatePaykitRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.SparkExitRepo
import to.bitkit.repositories.SparkExitState
import to.bitkit.repositories.UsdtRepo
import to.bitkit.repositories.WakeRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.repositories.WalletState
import to.bitkit.services.AppForeground
import to.bitkit.services.CoreService
import to.bitkit.services.MigrationService
import to.bitkit.services.NodeServiceFgState
import to.bitkit.services.OnchainService
import to.bitkit.services.PaykitSdkService
import to.bitkit.services.RNKeychain
import to.bitkit.services.RNKeychainKey
import to.bitkit.services.core.Bip39Service
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.InMemoryDataStore
import to.bitkit.test.connectionRecoveryFixture
import to.bitkit.test.idleOnchainEventPump
import to.bitkit.test.readyOnchainReadiness
import to.bitkit.usecases.SaveWalletSeedUseCase
import to.bitkit.usecases.WipeWalletUseCase
import java.io.File
import java.lang.reflect.Modifier
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.ExperimentalTime

/**
 * Every way to get a wallet opens the one of bitkit-core. Only a create notes it as created before that: the note is
 * the proof that nothing ever used this seed, and spares the wallet its scan.
 */
@OptIn(ExperimentalTime::class)
class OnchainSwitchTest : BaseUnitTest() {
    @get:Rule(order = 1)
    val folder = TemporaryFolder()

    private val secrets = mutableMapOf<String, String>()
    private val keychain = mock<Keychain>()
    private val settingsStore = mock<SettingsStore>()
    private val cacheStore = mock<CacheStore>()
    private val coreService = mock<CoreService>()
    private val lightningRepo = mock<LightningRepo>()
    private val backupRepo = mock<BackupRepo>()
    private val hwWalletRepo = mock<HwWalletRepo>()
    private val vssClients = VssClientCoordinator()
    private val connectionRecovery = connectionRecoveryFixture(settingsStore, vssClients = vssClients)
    private val profileRemovalStore = ProfileRemovalStore.inMemoryForTesting()

    private val core = mock<OnchainWalletCore>()
    private lateinit var onchainWallet: OnchainWalletService
    private lateinit var saveWalletSeed: SaveWalletSeedUseCase
    private lateinit var wipeWallet: WipeWalletUseCase
    private lateinit var walletRepo: WalletRepo

    /** Whether the wallet was noted as created, at each open. */
    private val opens = mutableListOf<Boolean>()
    private val starter = mock<OnchainWalletStarter>()

    @Before
    fun setUp() {
        givenKeychain()
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData()))
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData()))
        whenever(core.storagePath(any())).thenReturn("/no_backup/onchain/regtest/wallet0")
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(LightningState()))
        whenever(lightningRepo.nodeEventUpdates).thenReturn(MutableSharedFlow())
        whenever { lightningRepo.stop() }.thenReturn(Result.success(Unit))
        whenever { lightningRepo.wipeStorage(any()) }.thenReturn(Result.success(Unit))
        whenever { coreService.wipeData() }.thenReturn(Result.success(Unit))
        whenever(backupRepo.restoreInProgress).thenReturn(MutableStateFlow(false))
        whenever(hwWalletRepo.wallets).thenReturn(MutableStateFlow(persistentListOf()))
        whenever { hwWalletRepo.resetState() }.thenReturn(Result.success(Unit))
        val words = mock<OnchainService>()
        whenever { words.generateMnemonic(any()) }.thenReturn("new words")
        whenever(coreService.onchain).thenReturn(words)

        // An open must get as far as the store here, or the checks below could not fail
        val watchOnlyAccounts = mock<WatchOnlyAccountStore>()
        whenever { watchOnlyAccounts.load() }.thenReturn(emptyList())
        onchainWallet = OnchainWalletService(
            ioDispatcher = testDispatcher,
            keychain = keychain,
            settingsStore = settingsStore,
            watchOnlyAccountStore = watchOnlyAccounts,
            floorStore = OnchainRevealFloorStore(InMemoryDataStore(OnchainRevealFloorData())),
            createdMark = createdMarkIn(folder),
            core = core,
            ldkIndexReader = mock(),
            reservedIndexes = { emptyMap() },
            pump = idleOnchainEventPump(),
            clock = Clock.System,
        )
        whenever { starter.ensureOpen(any()) }.doSuspendableAnswer {
            opens += createdMarkFile(folder, 0).exists()
            runCatching { onchainWallet.open(it.getArgument(0)) }
            Unit
        }
        saveWalletSeed = SaveWalletSeedUseCase(
            keychain, onchainWallet, createdMarkIn(folder), testDispatcher, cacheStore,
        )
        wipeWallet = wipeUseCase(onchainWallet)
        walletRepo = walletRepo()
    }

    @Test
    fun `a create notes the wallet as created and opens it`() = test {
        assertTrue(walletRepo.createWallet("passphrase").isSuccess)

        assertEquals("new words", secrets[Keychain.Key.BIP39_MNEMONIC.name])
        assertEquals(listOf(true), opens)
        verify(core, atLeastOnce()).open(any(), anyOrNull(), any(), any(), any())
    }

    @Test
    fun `a wipe takes the note away, and a restore or an import makes none`() = test {
        assertTrue(walletRepo.createWallet("passphrase").isSuccess)
        wipe()

        assertTrue(walletRepo.restoreWallet("old words", null).isSuccess)
        starter.ensureOpen()
        assertEquals("old words", secrets[Keychain.Key.BIP39_MNEMONIC.name])
        wipe()

        importOldWallet()
        starter.ensureOpen()
        assertEquals("words of the old app", secrets[Keychain.Key.BIP39_MNEMONIC.name])

        assertEquals(listOf(true, false, false), opens)
    }

    @Test
    fun `whatever is asked of the starter before it was started leaves the wallet alone`() = test {
        val wallet = mock<OnchainWalletService>()
        val readiness = OnchainReadiness()
        val before = readiness.state.value
        val walletState = MutableStateFlow(WalletState(walletExists = true))
        val lane = StandardTestDispatcher(testScheduler)
        val starter = starter(lane, wallet, readiness, mock { on { this.walletState } doReturn walletState })
        val asked = mutableSetOf("start", "getRounds")
        suspend fun ask(name: String, call: suspend () -> Unit) {
            asked += name
            call()
        }

        ask("ensureOpen") { starter.ensureOpen() }
        ask("retry") { assertTrue(starter.retry().isFailure) }
        ask("sync") { assertTrue(starter.sync(OnchainSyncReason.PULL_TO_REFRESH).isFailure) }
        ask("requestSync") { starter.requestSync(OnchainSyncReason.PULL_TO_REFRESH) }
        ask("scanSoon") { starter.scanSoon() }
        ask("beforeNodeStarts") { starter.beforeNodeStarts(0) }
        ask("afterNodeStarted") { starter.afterNodeStarted() }
        ask("reconcileWithSettings") { starter.reconcileWithSettings() }
        ask("holdScan") { starter.holdScan(OnchainScanHold.RECEIVE_ADDRESS).close() }
        ask("watchAddress") { withTimeoutOrNull(1.minutes) { starter.watchAddress("address").collect {} } }
        ask("compareServer") { starter.compareServer() }
        ask("afterOwnTransaction") { starter.afterOwnTransaction() }
        ask("isHistoryComplete") { assertFalse(starter.isHistoryComplete()) }
        ask("changeServer") {
            var hasFollowed = false
            starter.changeServer("tcp://new:50001") { Result.success(Unit).also { hasFollowed = true } }
            assertTrue(hasFollowed, "the node changes without the wallet")
        }
        ask("setWiping") {
            starter.setWiping(true)
            starter.setWiping(false)
        }

        testScheduler.advanceUntilIdle()
        // The start of the node is noted whoever starts it: from then on its index in VSS proves nothing
        verify(wallet).nodeStarts(0)
        verifyNoMoreInteractions(wallet)
        assertEquals(before, readiness.state.value)
        val callable = OnchainWalletStarter::class.java.declaredMethods
            .filter { Modifier.isPublic(it.modifiers) && '$' !in it.name }.map { it.name.substringBefore('-') }
        assertEquals(callable.toSet(), asked)
    }

    private fun starter(
        dispatcher: CoroutineDispatcher,
        wallet: OnchainWalletService,
        readiness: OnchainReadiness,
        walletRepo: WalletRepo,
    ) = OnchainWalletStarter(
        bgDispatcher = dispatcher,
        wallet = wallet,
        readiness = readiness,
        walletRepo = { walletRepo },
        lightningRepo = { lightningRepo },
        backupRepo = { backupRepo },
        connectivityRepo = mock(),
        appForeground = AppForeground(),
        nodeServiceFgState = NodeServiceFgState(),
        keychain = keychain,
        profileRemovalStore = ProfileRemovalStore.inMemoryForTesting(),
        settingsStore = settingsStore,
        watchOnlyAccountStore = mock(),
        watchOnlyAccountRepo = { mock() },
        watchOnlyAccountsWork = mock(),
        sparkRepo = { mock() },
        clock = Clock.System,
    )

    @Test
    fun `the app starts the on-chain wallet in one place`() {
        val starts = Regex("""[sS]tarter\.start\(""")
        val starting = File("src/main/java/to/bitkit").walkTopDown().filter { it.extension == "kt" }
            .flatMap { file -> starts.findAll(file.readText()).map { file.nameWithoutExtension } }

        assertEquals(listOf("App"), starting.toList())
    }

    private suspend fun wipe() {
        assertTrue(wipeWallet(resetWalletState = {}, onSuccess = {}).isSuccess)
        assertTrue(secrets.isEmpty())
        assertFalse(createdMarkFile(folder, 0).exists())
        verify(core, atLeastOnce()).deleteStore(any())
    }

    private suspend fun importOldWallet() {
        val rnKeychain = mock<RNKeychain>()
        whenever { rnKeychain.load(RNKeychainKey.MNEMONIC) }.thenReturn("words of the old app")
        val bip39Service = mock<Bip39Service>()
        whenever { bip39Service.validateMnemonic(any()) }.thenReturn(Result.success(Unit))
        val context = mock<Context>()
        whenever(context.applicationContext).thenReturn(context)
        whenever(context.filesDir).thenReturn(folder.root)
        val job = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO)) {
            File(folder.root, "rn_migration.preferences_pb")
        }
        try {
            val service = MigrationService(
                context = context,
                keychain = keychain,
                settingsStore = settingsStore,
                bip39Service = bip39Service,
                saveWalletSeed = saveWalletSeed,
                rnMigrationStore = store,
                androidKeyStore = { mock() },
                rnKeychain = rnKeychain,
            )
            connectionRecovery.withIdentityChange { service.migrateFromReactNative() }
        } finally {
            job.cancelAndJoin()
        }
    }

    private fun givenKeychain() {
        whenever(keychain.exists(any())).thenAnswer { it.getArgument<String>(0) in secrets }
        whenever(keychain.loadString(any())).thenAnswer { secrets[it.getArgument<String>(0)] }
        whenever { keychain.saveString(any(), any()) }.thenAnswer { secrets[it.getArgument(0)] = it.getArgument(1) }
        whenever { keychain.delete(any()) }.thenAnswer { secrets.remove(it.getArgument<String>(0)) }
        whenever { keychain.wipe(any()) }.thenAnswer { secrets.clear() }
    }

    private fun walletRepo() = WalletRepo(
        bgDispatcher = testDispatcher,
        keychain = keychain,
        coreService = coreService,
        settingsStore = settingsStore,
        lightningRepo = lightningRepo,
        cacheStore = cacheStore,
        preActivityMetadataRepo = mock(),
        deriveBalanceStateUseCase = mock(),
        wipeWalletUseCase = wipeWallet,
        privatePaykitAddressReservationRepo = mock(),
        transferRepo = mock(),
        activityRepo = mock(),
        hwWalletRepo = hwWalletRepo,
        connectionRecovery = connectionRecovery,
        wipeCoordinator = { mock() },
        profileRemovalStore = profileRemovalStore,
        sparkRepo = mock(),
        sparkExitRepo = mock<SparkExitRepo> { on { state } doReturn MutableStateFlow(SparkExitState()) },
        backupRepo = backupRepo,
        vssClients = vssClients,
        invoiceParser = { it },
        saveWalletSeed = saveWalletSeed,
        onchainReadiness = readyOnchainReadiness(),
        onchainStarter = { starter },
        clock = Clock.System,
    )

    private fun wipeUseCase(onchainWallet: OnchainWalletService): WipeWalletUseCase {
        val sharing = mock<ContactPaymentSettingsRepo>()
        whenever { sharing.withWalletWipe<Unit>(any(), any()) }.doSuspendableAnswer {
            it.getArgument<suspend (suspend () -> Unit) -> Unit>(0)(it.getArgument(1))
        }
        val paykit = mock<PrivatePaykitRepo>()
        whenever { paykit.withProfileDeletionPaused<Unit>(any()) }.doSuspendableAnswer {
            it.getArgument<suspend (PrivatePaykitRepo.ProfileDeletionPause) -> Unit>(0)
                .invoke(PrivatePaykitRepo.ProfileDeletionPause())
        }
        whenever { paykit.finishProfileRemoval(any()) }.thenReturn(Result.success(Unit))
        whenever { paykit.removePublishedEndpointsForCleanup(any()) }.thenReturn(Result.success(Unit))
        val pubky = mock<PubkyRepo>()
        whenever { pubky.withWalletWipeAdmission<Unit>(any()) }.doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(0).invoke()
        }
        whenever { pubky.removeBitkitPaymentEndpoints() }.thenReturn(Result.success(Unit))
        val usdt = mock<UsdtRepo>()
        whenever { usdt.wipe(any()) }.doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(0).invoke()
            Result.success(Unit)
        }
        val wake = mock<WakeRepo>()
        whenever { wake.unregister() }.thenReturn(Result.success(Unit))
        val migration = mock<MigrationService>()
        whenever { migration.removeLegacyAppData() }.thenReturn(Result.success(Unit))
        val task = mock<Task<Void>> { on { isComplete } doReturn true }
        val messaging = mock<FirebaseMessaging> { on { unregister() } doReturn task }
        val installations = mock<FirebaseInstallations> { on { delete() } doReturn task }
        val sdk = PaykitSdkService(
            mock(),
            keychain,
            mock(),
            settingsStore = mock(),
            profileRemovalStore = profileRemovalStore,
        ) { mock() }
        return WipeWalletUseCase(
            bgDispatcher = testDispatcher,
            backupRepo = backupRepo,
            keychain = keychain,
            coreService = coreService,
            usdtRepo = usdt,
            paykitUsdtPaymentRepo = mock(),
            paykitReceiptRepo = mock(),
            db = mock(),
            settingsStore = settingsStore,
            cacheStore = cacheStore,
            watchOnlyAccountRepo = mock(),
            widgetsStore = mock(),
            blocktankRepo = mock(),
            activityRepo = mock(),
            hwWalletRepo = hwWalletRepo,
            lightningRepo = lightningRepo,
            pubkyRepo = pubky,
            pubkySwapsRouteRepo = mock(),
            privatePaykitRepo = { paykit },
            privatePaykitAddressReservationRepo = mock(),
            firebaseMessaging = messaging,
            firebaseInstallations = installations,
            migrationService = migration,
            paykitSdkService = sdk,
            profileRemovalStore = profileRemovalStore,
            contactPaymentSettingsRepo = { sharing },
            connectionRecovery = connectionRecovery,
            wakeRepo = wake,
            watchLinkRepo = { mock() },
            onchainWallet = onchainWallet,
            onchainStarter = mock(),
        )
    }
}
