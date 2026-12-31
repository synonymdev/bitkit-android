package to.bitkit.ui

import android.content.Context
import androidx.compose.runtime.snapshots.Snapshot
import androidx.lifecycle.viewModelScope
import app.cash.turbine.test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.WalletChangeStillRunning
import to.bitkit.data.WalletConnectionRecovery
import to.bitkit.data.WalletGate
import to.bitkit.data.WalletResetRecovery
import to.bitkit.data.backup.RESTORE_CALL_LIMIT
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.KeychainError
import to.bitkit.data.keychain.hasPendingWalletRestore
import to.bitkit.models.BackupCategory
import to.bitkit.onchain.OnchainSyncReason
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.BlocktankRepo
import to.bitkit.repositories.ConnectivityRepo
import to.bitkit.repositories.ConnectivityState
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySwapsRouteRepo
import to.bitkit.repositories.RestoredPubkySwaps
import to.bitkit.repositories.WalletRepo
import to.bitkit.repositories.WalletState
import to.bitkit.security.WipeCoordinator
import to.bitkit.security.WipeReason
import to.bitkit.security.WipeState
import to.bitkit.services.MigrationService
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.connectionRecoveryFixture
import to.bitkit.test.idleOnchainStarter
import to.bitkit.test.idleSparkRepo
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.usecases.WalletAlreadyExists
import to.bitkit.utils.AppError
import to.bitkit.viewmodels.RestoreState
import to.bitkit.viewmodels.WalletViewModel
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class WalletViewModelTest : BaseUnitTest() {
    private val onchainStarter = idleOnchainStarter()
    private lateinit var sut: WalletViewModel

    private val context = mock<Context>()
    private val walletRepo = mock<WalletRepo>()
    private val lightningRepo = mock<LightningRepo>()
    private val settingsStore = mock<SettingsStore>()
    private val recoveryKeychain = mock<Keychain>()
    private lateinit var connectionRecovery: WalletConnectionRecovery
    private var currentBinding = "test-wallet-binding"
    private val backupRepo = mock<BackupRepo>()
    private val blocktankRepo = mock<BlocktankRepo>()
    private val pubkyRepo = mock<PubkyRepo>()
    private val migrationService = mock<MigrationService>()
    private val connectivityRepo = mock<ConnectivityRepo>()
    private val wipeCoordinator = mock<WipeCoordinator>()
    private val pubkySwapsRouteRepo = mock<PubkySwapsRouteRepo>()
    private val sparkRepo = idleSparkRepo()

    private val walletState = MutableStateFlow(WalletState())
    private val walletGate = WalletGate(mock(), ProfileRemovalStore.inMemoryForTesting())
    private val isWiping = MutableStateFlow(false)
    private val restoreInProgress = MutableStateFlow(false)
    private val isOnline = MutableStateFlow(ConnectivityState.CONNECTED)
    private val wipeState = MutableStateFlow<WipeState>(WipeState.Idle)

    @Before
    fun setUp() = runBlocking {
        whenever(context.getString(any())).thenReturn("")
        whenever(walletRepo.walletState).thenReturn(walletState)
        whenever(backupRepo.isWiping).thenReturn(isWiping)
        whenever(walletRepo.checkWalletAvailable()).thenReturn(Result.success(Unit))
        whenever(walletRepo.refreshReceiveState()).thenReturn(Result.success(Unit))
        whenever(migrationService.isMigrationChecked()).thenReturn(true)
        whenever { backupRepo.hasPendingWalletRestore() }.thenReturn(false)
        whenever(backupRepo.restoreInProgress).thenReturn(restoreInProgress)
        whenever(connectivityRepo.isOnline).thenReturn(isOnline)
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData()))
        whenever(wipeCoordinator.state).thenReturn(wipeState)

        connectionRecovery = connectionRecoveryFixture(settingsStore, recoveryKeychain) { currentBinding }
        sut = createViewModel()
    }

    private fun createViewModel() = WalletViewModel(
        context = context,
        bgDispatcher = testDispatcher,
        walletRepo = walletRepo,
        lightningRepo = lightningRepo,
        settingsStore = settingsStore,
        backupRepo = backupRepo,
        blocktankRepo = blocktankRepo,
        pubkyRepo = pubkyRepo,
        migrationService = migrationService,
        connectivityRepo = connectivityRepo,
        connectionRecovery = connectionRecovery,
        wipeCoordinator = wipeCoordinator,
        pubkySwapsRouteRepo = pubkySwapsRouteRepo,
        walletGate = walletGate,
        sparkRepo = sparkRepo,
        onchainStarter = onchainStarter,
    )

    @Test
    fun `clear cleanup state resumes deferred rn migration`() = test {
        walletState.value = WalletState(walletResetRecovery = WalletResetRecovery.Unavailable)
        whenever(walletRepo.checkWalletAvailable()).thenReturn(Result.failure(AppError("temporarily unreadable")))
        whenever(migrationService.isMigrationChecked()).thenReturn(false)
        whenever(migrationService.hasRNWalletData()).thenReturn(true)
        createViewModel()
        advanceUntilIdle()
        verify(migrationService, never()).migrateFromReactNative()

        whenever(walletRepo.checkWalletAvailable()).thenReturn(Result.success(Unit))
        walletState.value = WalletState(walletResetRecovery = WalletResetRecovery.Clear)
        advanceUntilIdle()

        verify(migrationService).migrateFromReactNative()
    }

    @Test
    fun `read retry resumes deferred rn migration without a state emission`() = test {
        whenever(walletRepo.checkWalletAvailable()).thenReturn(Result.failure(AppError("temporarily unreadable")))
        whenever(migrationService.isMigrationChecked()).thenReturn(false)
        whenever(migrationService.hasRNWalletData()).thenReturn(true)
        val recovering = createViewModel()
        advanceUntilIdle()
        verify(migrationService, never()).migrateFromReactNative()

        whenever(walletRepo.checkWalletAvailable()).thenReturn(Result.success(Unit))
        recovering.refreshWalletResetRecovery()
        advanceUntilIdle()

        verify(migrationService).migrateFromReactNative()
    }

    @Test
    fun `reconnect resumes deferred migration once and blocks replacement while held`() = test {
        whenever(walletRepo.checkWalletAvailable()).thenReturn(Result.failure(AppError("temporarily unreadable")))
        whenever(migrationService.isMigrationChecked()).thenReturn(false)
        whenever(migrationService.hasRNWalletData()).thenReturn(true)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(migrationService.migrateFromReactNative()).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
        }
        val recovering = createViewModel()
        advanceUntilIdle()
        assertTrue(recovering.isCheckingRNMigration.value)
        whenever(walletRepo.checkWalletAvailable()).thenReturn(Result.success(Unit))
        isOnline.value = ConnectivityState.DISCONNECTED
        runCurrent()
        isOnline.value = ConnectivityState.CONNECTED
        entered.await()
        recovering.refreshWalletResetRecovery()
        walletState.value = WalletState(walletResetRecovery = WalletResetRecovery.Unavailable)
        walletState.value = WalletState(walletResetRecovery = WalletResetRecovery.Clear)
        recovering.createWallet(null)
        recovering.restoreWallet("replacement", null)
        assertTrue(recovering.isCheckingRNMigration.value)
        verify(walletRepo, never()).createWallet(anyOrNull())
        verify(walletRepo, never()).restoreWallet(any(), anyOrNull())
        verify(backupRepo, never()).setRestorePending(true)
        release.complete(Unit)
        advanceUntilIdle()
        verify(migrationService).migrateFromReactNative()
        assertFalse(recovering.isCheckingRNMigration.value)
        recovering.refreshWalletResetRecovery()
        advanceUntilIdle()
        verify(migrationService).migrateFromReactNative()
    }

    @Test
    fun `unavailable migration metadata does not classify rn data as absent`() = test {
        var unreadable = true
        whenever(migrationService.isMigrationChecked()).doSuspendableAnswer {
            check(!unreadable) { "metadata unreadable" }
            false
        }
        val recovering = createViewModel()
        advanceUntilIdle()
        assertTrue(recovering.isCheckingRNMigration.value)
        assertTrue(recovering.isRNMigrationUnavailable.value)
        verify(migrationService, never()).markMigrationChecked()
        unreadable = false
        whenever(migrationService.hasRNWalletData()).thenReturn(true)
        recovering.refreshWalletResetRecovery()
        advanceUntilIdle()
        verify(migrationService).migrateFromReactNative()
        assertFalse(recovering.isCheckingRNMigration.value)
        assertFalse(recovering.isRNMigrationUnavailable.value)
    }

    @Test
    fun `a keychain that cannot be read offers retry, and the retry opens the wallet that is there`() = test {
        walletState.value = WalletState(walletExists = true)
        whenever(migrationService.isMigrationChecked()).thenReturn(false)
        whenever(migrationService.hasRNWalletData()).thenReturn(true)
        var isUnreadable = true
        whenever(migrationService.hasNativeWalletData()).thenAnswer {
            if (isUnreadable) throw AppError("keychain unreadable") else true
        }
        val recovering = createViewModel()
        advanceUntilIdle()
        assertTrue(recovering.isCheckingRNMigration.value)
        assertTrue(recovering.isRNMigrationUnavailable.value)

        // Also while it stays unreadable
        recovering.refreshWalletResetRecovery()
        advanceUntilIdle()
        assertTrue(recovering.isRNMigrationUnavailable.value)
        verify(migrationService, never()).finishInterruptedImport()
        verify(migrationService, never()).markMigrationChecked()

        isUnreadable = false
        recovering.refreshWalletResetRecovery()
        advanceUntilIdle()

        assertFalse(recovering.isCheckingRNMigration.value)
        assertFalse(recovering.isRNMigrationUnavailable.value)
        assertTrue(recovering.walletExists)
        inOrder(migrationService) {
            verify(migrationService).finishInterruptedImport()
            verify(migrationService).markMigrationChecked()
        }
        verify(migrationService, never()).migrateFromReactNative()
    }

    @Test
    fun `a keychain that fails right before the import starts none, and the retry does`() = test {
        whenever(migrationService.isMigrationChecked()).thenReturn(false)
        whenever(migrationService.hasRNWalletData()).thenReturn(true)
        var reads = 0
        var isUnreadable = true
        whenever(migrationService.hasNativeWalletData()).thenAnswer {
            if (reads++ > 0 && isUnreadable) throw AppError("keychain unreadable") else false
        }
        val recovering = createViewModel()
        advanceUntilIdle()
        assertTrue(recovering.isRNMigrationUnavailable.value)
        verify(migrationService, never()).migrateFromReactNative()
        verify(migrationService, never()).markMigrationChecked()

        isUnreadable = false
        recovering.refreshWalletResetRecovery()
        advanceUntilIdle()

        verify(migrationService).migrateFromReactNative()
        assertFalse(recovering.isRNMigrationUnavailable.value)
    }

    @Test
    fun `a wallet whose migration is checked never asks the keychain for it`() = test {
        whenever(migrationService.hasNativeWalletData()).thenAnswer { throw AppError("keychain unreadable") }
        val viewModel = createViewModel()
        advanceUntilIdle()

        assertFalse(viewModel.isCheckingRNMigration.value)
        assertFalse(viewModel.isRNMigrationUnavailable.value)
        verify(migrationService, never()).hasNativeWalletData()
    }

    @Test
    fun `native migration status write failure offers retry without replacing the wallet`() = test {
        whenever(walletRepo.walletExists()).thenReturn(true)
        walletState.value = WalletState(walletExists = true)
        whenever(migrationService.isMigrationChecked()).thenReturn(false)
        whenever(migrationService.hasNativeWalletData()).thenReturn(true)
        var unwritable = true
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(migrationService.markMigrationChecked()).doSuspendableAnswer {
            check(!unwritable) { "metadata write failed" }
            entered.complete(Unit)
            release.await()
        }
        val recovering = createViewModel()
        advanceUntilIdle()
        assertTrue(recovering.walletExists)
        assertTrue(recovering.isCheckingRNMigration.value)
        assertTrue(recovering.isRNMigrationUnavailable.value)
        recovering.createWallet(null)
        recovering.restoreWallet("replacement", null)
        verify(walletRepo, never()).createWallet(anyOrNull())
        verify(walletRepo, never()).restoreWallet(any(), anyOrNull())
        verify(migrationService, never()).migrateFromReactNative()

        unwritable = false
        clearInvocations(migrationService)
        recovering.refreshWalletResetRecovery()
        entered.await()
        recovering.refreshWalletResetRecovery()
        assertTrue(recovering.isCheckingRNMigration.value)
        assertFalse(recovering.isRNMigrationUnavailable.value)
        release.complete(Unit)
        advanceUntilIdle()
        assertTrue(recovering.walletExists)
        assertFalse(recovering.isCheckingRNMigration.value)
        assertFalse(recovering.isRNMigrationUnavailable.value)
        verify(migrationService).markMigrationChecked()
        verify(migrationService, never()).migrateFromReactNative()
    }

    @Test
    fun `unavailable cleanup keeps retries from migrating or exposing onboarding`() = test {
        whenever(walletRepo.checkWalletAvailable()).thenReturn(Result.failure(AppError("reset pending")))
        val recovering = createViewModel()
        recovering.refreshWalletResetRecovery()
        isOnline.value = ConnectivityState.DISCONNECTED
        runCurrent()
        isOnline.value = ConnectivityState.CONNECTED
        advanceUntilIdle()
        assertTrue(recovering.isCheckingRNMigration.value)
        verify(migrationService, never()).migrateFromReactNative()
        verify(migrationService, never()).markMigrationChecked()
    }

    @Test
    fun `fresh installation completes migration classification without importing`() = test {
        whenever(migrationService.isMigrationChecked()).thenReturn(false)
        whenever(migrationService.hasRNWalletData()).thenReturn(false)
        val recovering = createViewModel()
        advanceUntilIdle()
        assertFalse(recovering.isCheckingRNMigration.value)
        verify(migrationService).markMigrationChecked()
        verify(migrationService, never()).migrateFromReactNative()
    }

    @Test
    fun `failed inner cleanup admission retains migration for explicit retry`() = test {
        var checks = 0
        whenever(migrationService.isMigrationChecked()).doSuspendableAnswer {
            checks += 1
            if (checks >= 2) {
                whenever(walletRepo.checkWalletAvailable()).thenReturn(Result.failure(AppError("read failed")))
            }
            false
        }
        whenever(migrationService.hasRNWalletData()).thenReturn(true)
        val recovering = createViewModel()
        advanceUntilIdle()
        assertTrue(recovering.isCheckingRNMigration.value)
        verify(migrationService, never()).migrateFromReactNative()
        verify(migrationService, never()).markMigrationChecked()

        whenever(migrationService.isMigrationChecked()).thenReturn(false)
        whenever(walletRepo.checkWalletAvailable()).thenReturn(Result.success(Unit))
        recovering.refreshWalletResetRecovery()
        advanceUntilIdle()
        verify(migrationService).migrateFromReactNative()
        assertFalse(recovering.isCheckingRNMigration.value)
    }

    @Test
    fun `native wallet completes migration classification without importing rn data`() = test {
        whenever(migrationService.isMigrationChecked()).thenReturn(false)
        whenever(migrationService.hasNativeWalletData()).thenReturn(true)
        val recovering = createViewModel()
        advanceUntilIdle()
        assertFalse(recovering.isCheckingRNMigration.value)
        // The PIN first: once the migration is checked nothing asks for it
        inOrder(migrationService) {
            verify(migrationService).finishInterruptedImport()
            verify(migrationService).markMigrationChecked()
        }
        verify(migrationService, never()).migrateFromReactNative()
    }

    @Test
    fun `active wipe rejects a queued reset recovery action`() = test {
        isWiping.value = true
        sut.finishPendingWalletReset("original").join()
        verify(walletRepo, never()).wipeWallet(any(), anyOrNull())
        assertFalse(sut.isFinishingWalletReset.value)
    }

    @Test
    fun `a reset that a running change of the wallet holds up asks to try again`() = test {
        whenever(context.getString(R.string.security__wipe_gate_setup_running)).thenReturn("Try again.")
        whenever(walletRepo.wipeWallet(any(), anyOrNull())).thenReturn(Result.failure(WalletChangeStillRunning()))

        ToastEventBus.events.test {
            sut.finishPendingWalletReset("original").join()
            assertEquals("Try again.", awaitItem().description)
        }
        assertFalse(sut.isFinishingWalletReset.value)
    }

    @Test
    fun `failed reset admission blocks restore preparation and replacement seed`() = test {
        whenever(walletRepo.checkWalletAvailable()).thenReturn(Result.failure(AppError("reset pending")))
        sut.restoreWallet("replacement", null)
        sut.createWallet(null)
        verify(walletRepo, never()).restoreWallet(any(), anyOrNull())
        verify(walletRepo, never()).createWallet(anyOrNull())
        verify(backupRepo, never()).setRestorePending(true)
    }

    @Test
    fun `refreshState asks for savings and reads the balances`() = test {
        sut.refreshState()
        advanceUntilIdle()

        verify(onchainStarter).requestSync(OnchainSyncReason.PULL_TO_REFRESH)
        verify(walletRepo).syncBalances()
    }

    @Test
    fun `refreshReceiveState should refresh receive state`() = test {
        sut.refreshReceiveState()

        verify(blocktankRepo).refreshInfo()
        verify(walletRepo).refreshReceiveState()
    }

    @Test
    fun `pull to refresh ends with the sync of savings, and the balances wait for nothing`() = test {
        val synced = CompletableDeferred<Result<Unit>>()
        whenever(onchainStarter.sync(any())).doSuspendableAnswer { synced.await() }

        sut.onPullToRefresh()
        advanceUntilIdle()
        assertTrue(sut.isRefreshing.value)
        verify(walletRepo).syncBalances()

        synced.complete(Result.success(Unit))
        advanceUntilIdle()
        assertFalse(sut.isRefreshing.value)
        verify(onchainStarter).sync(OnchainSyncReason.PULL_TO_REFRESH)
    }

    @Test
    fun `wipeWallet should begin a coordinated wipe for the given reason`() = test {
        whenever(wipeCoordinator.begin(WipeReason.USER_RESET)).thenReturn(Result.success(Unit))
        sut.wipeWallet(WipeReason.USER_RESET)

        verify(wipeCoordinator).begin(WipeReason.USER_RESET)
        verify(walletRepo, never()).wipeWallet(any(), isNull())
    }

    @Test
    fun `RN migration check waits until the wipe gate is down`() = test {
        wipeState.value = WipeState.Running
        clearInvocations(migrationService)

        WalletViewModel(
            context = context,
            bgDispatcher = testDispatcher,
            walletRepo = walletRepo,
            lightningRepo = lightningRepo,
            settingsStore = settingsStore,
            backupRepo = backupRepo,
            blocktankRepo = blocktankRepo,
            pubkyRepo = pubkyRepo,
            migrationService = migrationService,
            connectivityRepo = connectivityRepo,
            connectionRecovery = connectionRecovery,
            wipeCoordinator = wipeCoordinator,
            pubkySwapsRouteRepo = pubkySwapsRouteRepo,
            walletGate = walletGate,
            sparkRepo = sparkRepo,
            onchainStarter = onchainStarter,
        )
        advanceUntilIdle()
        verify(migrationService, never()).isMigrationChecked()

        wipeState.value = WipeState.Idle
        advanceUntilIdle()
        verify(migrationService).isMigrationChecked()
    }

    @Test
    fun `walletExists starts from the wallet state without reading the keychain`() = test {
        walletState.value = walletState.value.copy(walletExists = true)
        whenever(walletRepo.walletExists())
            .thenAnswer { throw KeychainError.FailedToLoad(Keychain.Key.BIP39_MNEMONIC.name) }

        val testSut = WalletViewModel(
            context = context,
            bgDispatcher = testDispatcher,
            walletRepo = walletRepo,
            lightningRepo = lightningRepo,
            settingsStore = settingsStore,
            backupRepo = backupRepo,
            blocktankRepo = blocktankRepo,
            pubkyRepo = pubkyRepo,
            migrationService = migrationService,
            connectivityRepo = connectivityRepo,
            connectionRecovery = connectionRecovery,
            wipeCoordinator = wipeCoordinator,
            pubkySwapsRouteRepo = pubkySwapsRouteRepo,
            walletGate = walletGate,
            sparkRepo = sparkRepo,
            onchainStarter = onchainStarter,
        )

        assertTrue(testSut.walletExists)
    }

    @Test
    fun `pending wallet restore is not offered while the wipe gate is up`() = test {
        whenever(backupRepo.hasPendingWalletRestore()).thenReturn(true)
        wipeState.value = WipeState.Running

        walletState.value = walletState.value.copy(walletExists = true)
        advanceUntilIdle()

        assertEquals(RestoreState.Initial, sut.restoreState.value)
    }

    @Test
    fun `pending wallet restore is offered once the wipe gate drops`() = test {
        whenever(backupRepo.hasPendingWalletRestore()).thenReturn(true)
        wipeState.value = WipeState.Blocked(AppError("unreadable"))
        walletState.value = walletState.value.copy(walletExists = true)
        advanceUntilIdle()

        wipeState.value = WipeState.Idle
        advanceUntilIdle()

        assertEquals(RestoreState.BackupFailed(1), sut.restoreState.value)
    }

    @Test
    fun `createWallet should call walletRepo createWallet`() = test {
        whenever(walletRepo.createWallet(anyOrNull())).thenReturn(Result.success(Unit))

        sut.createWallet(null)

        verify(walletRepo).createWallet(anyOrNull())
    }

    @Test
    fun `a second tap while a wallet is set up does nothing`() = test {
        val release = CompletableDeferred<Unit>()
        whenever(walletRepo.createWallet(anyOrNull())).doSuspendableAnswer {
            release.await()
            Result.success(Unit)
        }
        val first = launch { sut.createWallet(null) }
        runCurrent()
        assertTrue(sut.isSettingUpWallet.value)

        sut.createWallet("other")
        sut.restoreWallet("words", null)

        release.complete(Unit)
        first.join()
        assertFalse(sut.isSettingUpWallet.value)
        verify(walletRepo).createWallet(null)
        verify(walletRepo, never()).createWallet("other")
        verify(walletRepo, never()).restoreWallet(any(), anyOrNull())
    }

    @Test
    fun `a refusal because a wallet is stored leaves the state of that wallet alone`() = test {
        whenever(walletRepo.checkNoWalletStored()).thenReturn(Result.failure(WalletAlreadyExists()))

        whenever(context.getString(R.string.onboarding__error_wallet_exists)).thenReturn("Has a wallet.")

        ToastEventBus.events.test {
            sut.createWallet(null)
            assertEquals("Has a wallet.", awaitItem().description)
            sut.restoreWallet("words", null)
            assertEquals("Has a wallet.", awaitItem().description)
        }

        verify(backupRepo, never()).setRestorePending(any())
        verify(walletRepo, never()).createWallet(anyOrNull())
        verify(walletRepo, never()).restoreWallet(any(), anyOrNull())
    }

    @Test
    fun `a create or restore that got no turn says so and can be tried again`() = test {
        whenever(context.getString(R.string.security__wipe_gate_setup_running)).thenReturn("Try again.")
        val failure = Result.failure<Unit>(WalletChangeStillRunning())
        whenever(walletRepo.createWallet(anyOrNull())).thenReturn(failure, Result.success(Unit))
        whenever(walletRepo.restoreWallet(any(), anyOrNull())).thenReturn(failure, Result.success(Unit))

        listOf<suspend () -> Unit>({ sut.createWallet(null) }, { sut.restoreWallet("words", null) }).forEach { tap ->
            ToastEventBus.events.test {
                tap()
                assertEquals("Try again.", awaitItem().description)
                assertFalse(sut.isSettingUpWallet.value)
                tap()
                expectNoEvents()
            }
        }

        verify(walletRepo, times(2)).createWallet(null)
        verify(walletRepo, times(2)).restoreWallet("words", null)
    }

    @Test
    fun `a wallet created after a failed restore restores no backup`() = test {
        listOf(WalletChangeStillRunning(), AppError("disk full")).forEach { error ->
            whenever(walletRepo.restoreWallet(any(), anyOrNull())).thenReturn(Result.failure(error))
            sut.restoreWallet("words", null)
            assertEquals(RestoreState.Initial, sut.restoreState.value)
        }
        // The wallet is there before the create returns
        whenever(walletRepo.createWallet(anyOrNull())).doSuspendableAnswer {
            walletState.value = walletState.value.copy(walletExists = true)
            runCurrent()
            Result.success(Unit)
        }

        sut.createWallet(null)
        advanceUntilIdle()

        verify(backupRepo, never()).performFullRestoreFromLatestBackup(any(), anyOrNull())
        assertEquals(RestoreState.Initial, sut.restoreState.value)
    }

    @Test
    fun `restoreWallet should call walletRepo restoreWallet`() = test {
        whenever(walletRepo.restoreWallet(any(), anyOrNull())).thenReturn(Result.success(Unit))

        sut.restoreWallet("test_mnemonic", null)

        verify(walletRepo).restoreWallet(any(), anyOrNull())
    }

    @Test
    fun `addTagToSelected should call walletRepo addTagToSelected`() = test {
        sut.addTagToSelected("test_tag")

        verify(walletRepo).addTagToSelected("test_tag")
    }

    @Test
    fun `removeTag should call walletRepo removeTag`() = test {
        sut.removeTag("test_tag")

        verify(walletRepo).removeTag("test_tag")
    }

    @Test
    fun `openReceive resets the receive request once per sheet presentation`() = test {
        whenever(walletRepo.refreshReceiveState()).thenReturn(Result.success(Unit))

        assertTrue(sut.openReceive("first"))
        advanceUntilIdle()
        assertFalse(sut.openReceive("first"))
        advanceUntilIdle()

        verify(walletRepo, times(1)).refreshReceiveState()
        verify(walletRepo, times(1)).resetPreActivityMetadataTagsForCurrentInvoice()

        assertTrue(sut.openReceive("second"))
        advanceUntilIdle()

        verify(walletRepo, times(2)).refreshReceiveState()
    }

    @Test
    fun `updateBip21Invoice should pass the confirmed note to walletRepo`() = test {
        whenever(walletRepo.updateBip21Invoice(anyOrNull(), any())).thenReturn(Result.success(Unit))

        sut.updateBip21Invoice(4_000uL, "coffee")
        advanceUntilIdle()

        verify(walletRepo).updateBip21Invoice(4_000uL, "coffee")
    }

    @Test
    fun `updateBip21Description should call walletRepo updateBip21Description`() = test {
        sut.updateBip21Description("test_description")

        verify(walletRepo).setBip21Description("test_description")
    }

    @Test
    fun `backup restore should not be triggered when wallet exists while not restoring`() = test {
        assertEquals(RestoreState.Initial, sut.restoreState.value)

        walletState.value = walletState.value.copy(walletExists = true)

        verify(backupRepo, never()).performFullRestoreFromLatestBackup(any(), anyOrNull())
    }

    @Test
    fun `onBackupRestoreSuccess should reset restoreState`() = test {
        whenever(
            backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())
        ).thenReturn(Result.success(emptySet()))
        walletState.value = walletState.value.copy(walletExists = true)
        sut.restoreWallet("mnemonic", "passphrase")
        assertEquals(RestoreState.InProgress.Wallet, sut.restoreState.value)

        sut.onRestoreContinue()

        assertEquals(RestoreState.Settled, sut.restoreState.value)
    }

    @Test
    fun `restores swap routes once a wallet restore completes`() = test {
        whenever(pubkySwapsRouteRepo.isEnabled).thenReturn(true)
        whenever(pubkySwapsRouteRepo.restoredSwaps())
            .thenReturn(flowOf(RestoredPubkySwaps(listOf("swap"), emptyList())))
        whenever(pubkySwapsRouteRepo.awaitClaim(eq("swap"), any(), anyOrNull())).thenReturn(Result.success("txid"))
        whenever(context.getString(any())).thenReturn("text")
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())).thenReturn(
            Result.success(emptySet())
        )

        ToastEventBus.events.test {
            sut.restoreWallet("mnemonic", "passphrase")
            walletState.value = walletState.value.copy(walletExists = true)
            advanceUntilIdle()

            val toast = awaitItem()
            assertFalse(toast.autoHide)
            assertFalse(toast.interruptible)
        }
        assertEquals(RestoreState.Completed(emptySet()), sut.restoreState.value)
        verify(pubkySwapsRouteRepo).restoredSwaps()
        verify(pubkySwapsRouteRepo).awaitClaim(eq("swap"), any(), anyOrNull())
        verify(context).getString(R.string.wallet__swap_route_restored_title)
    }

    @Test
    fun `drives known swap routes after a restore without the Savings notice`() = test {
        whenever(pubkySwapsRouteRepo.isEnabled).thenReturn(true)
        whenever(pubkySwapsRouteRepo.restoredSwaps())
            .thenReturn(flowOf(RestoredPubkySwaps(emptyList(), listOf("swap"))))
        whenever(pubkySwapsRouteRepo.awaitClaim(eq("swap"), any(), anyOrNull())).thenReturn(Result.success("txid"))
        whenever(context.getString(any())).thenReturn("text")
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())).thenReturn(
            Result.success(emptySet())
        )

        sut.restoreWallet("mnemonic", "passphrase")
        walletState.value = walletState.value.copy(walletExists = true)
        advanceUntilIdle()

        verify(pubkySwapsRouteRepo).awaitClaim(eq("swap"), any(), anyOrNull())
        verify(context, never()).getString(R.string.wallet__swap_route_restored_title)
    }

    @Test
    fun `leaves swap routes alone after a restore while they are off`() = test {
        whenever(pubkySwapsRouteRepo.isEnabled).thenReturn(false)
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())).thenReturn(
            Result.success(emptySet())
        )

        sut.restoreWallet("mnemonic", "passphrase")
        walletState.value = walletState.value.copy(walletExists = true)
        advanceUntilIdle()

        assertEquals(RestoreState.Completed(emptySet()), sut.restoreState.value)
        verify(pubkySwapsRouteRepo, never()).restoredSwaps()
    }

    @Test
    fun `failed backup restore can be retried`() = test {
        val testError = AppError("restore failed")
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())).thenReturn(
            Result.failure(testError),
            Result.success(emptySet()),
        )
        sut.restoreWallet("mnemonic", "passphrase")
        walletState.value = walletState.value.copy(walletExists = true)
        advanceUntilIdle()
        assertEquals(RestoreState.BackupFailed(1, hasPendingWalletRestore = false), sut.restoreState.value)

        sut.onRestoreRetry()
        advanceUntilIdle()

        assertEquals(RestoreState.Completed(), sut.restoreState.value)
        verify(backupRepo, times(2)).performFullRestoreFromLatestBackup(any(), anyOrNull())
    }

    @Test
    fun `replacement cancels editor opening without leaving it busy`() = test {
        val reading = CompletableDeferred<Unit>()
        whenever(settingsStore.data).thenReturn(
            flow {
                reading.complete(Unit)
                awaitCancellation()
            }
        )
        sut.openConnectionRecovery()
        reading.await()
        connectionRecovery.withIdentityChange { }
        advanceUntilIdle()
        val cancelled = checkNotNull(sut.connectionEditor.value)
        assertFalse(cancelled.busy)
        assertEquals(null, cancelled.owner)
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData()))
        sut.retryRecoveryConnection()
        advanceUntilIdle()
        assertFalse(checkNotNull(sut.connectionEditor.value).busy)
        assertTrue(sut.connectionEditor.value?.owner != null)
    }

    @Test
    fun `replacement cancels editor save without retaining its old owner`() = test {
        sut.openConnectionRecovery()
        advanceUntilIdle()
        sut.editRecoveryElectrum("ssl://electrum.example.com:50002")
        val validating = CompletableDeferred<Unit>()
        whenever(lightningRepo.validateElectrumServer(any())).doSuspendableAnswer {
            validating.complete(Unit)
            awaitCancellation()
        }
        sut.saveRecoveryConnection()
        validating.await()
        connectionRecovery.withIdentityChange { }
        advanceUntilIdle()
        val cancelled = checkNotNull(sut.connectionEditor.value)
        assertFalse(cancelled.busy)
        assertEquals(null, cancelled.owner)
        assertFalse(cancelled.saved)
        sut.retryRecoveryConnection()
        advanceUntilIdle()
        assertTrue(sut.connectionEditor.value?.owner != null)
    }

    @Test
    fun `cancelled save cleanup cannot overwrite a newly opened editor`() = test {
        sut.openConnectionRecovery()
        advanceUntilIdle()
        val original = checkNotNull(sut.connectionEditor.value)
        sut.editRecoveryElectrum("ssl://electrum.example.com:50002")
        val validating = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(lightningRepo.validateElectrumServer(any())).doSuspendableAnswer {
            validating.complete(Unit)
            withContext(NonCancellable) { release.await() }
            Result.success(Unit)
        }
        sut.saveRecoveryConnection()
        validating.await()
        sut.closeConnectionRecovery()
        sut.openConnectionRecovery()
        runCurrent()
        val replacement = checkNotNull(sut.connectionEditor.value)
        assertTrue(replacement.id != original.id)
        assertTrue(replacement.busy)
        release.complete(Unit)
        advanceUntilIdle()
        val completed = checkNotNull(sut.connectionEditor.value)
        assertEquals(replacement.id, completed.id)
        assertFalse(completed.busy)
        assertFalse(completed.saved)
        assertTrue(completed.owner != null)
        assertEquals(null, completed.error)
    }

    @Test
    fun `editor retry reports one toast and inline error`() = test {
        sut.openConnectionRecovery()
        advanceUntilIdle()
        whenever(recoveryKeychain.loadString(WalletConnectionRecovery.KEY, 0))
            .thenAnswer { throw AppError("storage unavailable") }
        ToastEventBus.events.test {
            sut.retryRecoveryConnection()
            advanceUntilIdle()
            assertEquals("storage unavailable", awaitItem().description)
            expectNoEvents()
            assertEquals("storage unavailable", sut.connectionEditor.value?.error)
            assertFalse(checkNotNull(sut.connectionEditor.value).busy)
        }
        verify(backupRepo, never()).performFullRestoreFromLatestBackup(any(), anyOrNull())
    }

    @Test
    fun `cancelled editor retry releases busy state without toast`() = test {
        sut.openConnectionRecovery()
        advanceUntilIdle()
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull()))
            .thenReturn(Result.failure(CancellationException("cancelled")))
        ToastEventBus.events.test {
            sut.retryRecoveryConnection()
            advanceUntilIdle()
            assertFalse(checkNotNull(sut.connectionEditor.value).busy)
            assertFalse(sut.connectionRetryBusy.value)
            expectNoEvents()
        }
    }

    @Test
    fun `changed credential owner invalidates editor and permits explicit reopening`() = test {
        sut.openConnectionRecovery()
        advanceUntilIdle()
        val originalOwner = checkNotNull(sut.connectionEditor.value?.owner)
        currentBinding = "replacement-wallet-binding"
        ToastEventBus.events.test {
            sut.retryRecoveryConnection()
            advanceUntilIdle()
            val invalidated = checkNotNull(sut.connectionEditor.value)
            assertFalse(invalidated.busy)
            assertEquals(null, invalidated.owner)
            assertTrue(invalidated.error.orEmpty().contains("wallet changed"))
            expectNoEvents()
        }
        sut.retryRecoveryConnection()
        advanceUntilIdle()
        val reopened = checkNotNull(sut.connectionEditor.value)
        assertFalse(reopened.busy)
        assertTrue(reopened.owner != null && reopened.owner !== originalOwner)
        verify(backupRepo, never()).performFullRestoreFromLatestBackup(any(), anyOrNull())
    }

    @Test
    fun `each real keychain restore marker separately denies going on without the restore`() = test {
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull()))
            .thenReturn(Result.failure(AppError("backup unavailable")))
        val markers = mutableSetOf<String>()
        whenever(recoveryKeychain.exists(any())).thenAnswer { markers.contains(it.getArgument<String>(0)) }
        whenever(
            backupRepo.hasPendingWalletRestore()
        ).doSuspendableAnswer { recoveryKeychain.hasPendingWalletRestore() }
        for (pending in listOf(
            setOf(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name),
            setOf(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name),
            setOf(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name, Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name),
            emptySet(),
        )) {
            markers.clear()
            markers.addAll(pending)
            sut.onRestoreRetry()
            advanceUntilIdle()
            sut.onProceedWithoutRestore()
            advanceUntilIdle()
            assertEquals(pending.isEmpty(), sut.restoreState.value == RestoreState.Settled)
            assertEquals(pending.isEmpty(), walletGate.state.value.isRestoreAnswered)
        }
    }

    @Test
    fun `a marker that appears or cannot be read while the user goes on keeps the failed restore`() = test {
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull()))
            .thenReturn(Result.failure(AppError("backup unavailable")))
        for (isUnreadable in listOf(false, true)) {
            whenever(backupRepo.hasPendingWalletRestore()).thenReturn(false)
            sut.onRestoreRetry()
            advanceUntilIdle()
            var reads = 0
            whenever(backupRepo.hasPendingWalletRestore()).doSuspendableAnswer {
                if (++reads > 1 && isUnreadable) throw AppError("keychain unavailable")
                reads > 1
            }

            sut.onProceedWithoutRestore()
            advanceUntilIdle()

            assertEquals(2, reads)
            assertTrue(assertIs<RestoreState.BackupFailed>(sut.restoreState.value).hasPendingWalletRestore)
        }
    }

    @Test
    fun `the wallet stays closed from the restore on until it is answered`() = test {
        whenever(walletRepo.restoreWallet(any(), anyOrNull())).thenReturn(Result.success(Unit))
        val finishRestore = CompletableDeferred<Unit>()
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())).doSuspendableAnswer {
            finishRestore.await()
            Result.failure(AppError("backup unavailable"))
        }
        assertTrue(walletGate.state.value.isOpen)

        sut.restoreWallet("mnemonic", "passphrase")
        assertFalse(walletGate.state.value.isOpen)
        walletState.value = walletState.value.copy(walletExists = true)
        runCurrent()
        assertFalse(walletGate.state.value.isOpen)
        finishRestore.complete(Unit)
        advanceUntilIdle()
        assertIs<RestoreState.BackupFailed>(sut.restoreState.value)
        assertFalse(walletGate.state.value.isOpen)
        assertTrue(sut.isWalletInitializing.value)

        sut.onProceedWithoutRestore()
        advanceUntilIdle()
        assertTrue(walletGate.state.value.isOpen)
        assertFalse(sut.isWalletInitializing.value)
    }

    @Test
    fun `a screen that closes after the wallet backup was read leaves the wallet open to the next one`() = test {
        sut.viewModelScope.cancel()
        for (isFailed in listOf(false, true)) {
            clearInvocations(pubkyRepo)
            val closing = createViewModel()
            whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())).doSuspendableAnswer {
                if (!isFailed) awaitCancellation()
                Result.failure(AppError("activities unavailable"))
            }
            closing.onRestoreRetry()
            runCurrent()
            assertEquals(isFailed, closing.restoreState.value is RestoreState.BackupFailed)
            closing.viewModelScope.cancel()
            runCurrent()
            assertFalse(walletGate.state.value.isRestoreAnswered)
            verify(pubkyRepo, never()).scheduleInitializationAfterRestore()

            stubWalletExists()
            val next = createViewModel()
            runCurrent()

            assertEquals(RestoreState.Initial, next.restoreState.value)
            assertTrue(walletGate.state.value.isRestoreAnswered)
            verify(pubkyRepo).scheduleInitializationAfterRestore()
            next.viewModelScope.cancel()
        }
    }

    @Test
    fun `the next screen waits for the tail of a closed restore, and no longer than its limit`() = test {
        sut.viewModelScope.cancel()
        stubWalletExists()

        // The tail ends
        walletGate.setRestoreAnswered(false)
        restoreInProgress.value = true
        val waiting = createViewModel()
        runCurrent()
        assertFalse(walletGate.state.value.isRestoreAnswered)
        restoreInProgress.value = false
        runCurrent()
        assertTrue(walletGate.state.value.isRestoreAnswered)
        waiting.viewModelScope.cancel()

        // It does not end: what is owed decides
        for (isOwed in listOf(false, true)) {
            whenever(backupRepo.hasPendingWalletRestore()).thenReturn(false)
            walletGate.setRestoreAnswered(false)
            restoreInProgress.value = true
            val next = createViewModel()
            runCurrent()
            whenever(backupRepo.hasPendingWalletRestore()).thenReturn(isOwed)
            testScheduler.advanceTimeBy(RESTORE_CALL_LIMIT)
            assertFalse(walletGate.state.value.isRestoreAnswered)
            runCurrent()
            assertEquals(!isOwed, walletGate.state.value.isRestoreAnswered)
            assertEquals(isOwed, next.restoreState.value is RestoreState.BackupFailed)
            next.viewModelScope.cancel()
        }
    }

    @Test
    fun `a screen that closes while its restore is still owed keeps the wallet closed for the next one`() = test {
        var isOwed = false
        whenever(backupRepo.setRestoreUnread(any())).thenAnswer {
            isOwed = it.getArgument(0)
            Unit
        }
        whenever(backupRepo.hasPendingWalletRestore()).doSuspendableAnswer { isOwed }
        // The seed is stored and the screen closes before the restore began to read
        whenever(walletRepo.walletExists()).thenReturn(true)
        whenever(walletRepo.restoreWallet(any(), anyOrNull())).doSuspendableAnswer { awaitCancellation() }
        val closing = sut.viewModelScope.launch { sut.restoreWallet("mnemonic", null) }
        runCurrent()
        closing.cancel()
        sut.viewModelScope.cancel()
        runCurrent()
        assertTrue(isOwed)

        stubWalletExists()
        val next = createViewModel()
        runCurrent()

        assertTrue(assertIs<RestoreState.BackupFailed>(next.restoreState.value).hasPendingWalletRestore)
        assertFalse(walletGate.state.value.isRestoreAnswered)
        next.onProceedWithoutRestore()
        advanceUntilIdle()
        assertFalse(walletGate.state.value.isRestoreAnswered)
        verify(pubkyRepo, never()).scheduleInitializationAfterRestore()
    }

    @Test
    fun `admitted editor cancellation permits explicit fresh owner capture`() = test {
        val starting = CompletableDeferred<Unit>()
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())).doSuspendableAnswer {
            starting.complete(Unit)
            awaitCancellation()
        }
        sut.openConnectionRecovery()
        advanceUntilIdle()
        val originalOwner = sut.connectionEditor.value?.owner
        sut.retryRecoveryConnection()
        starting.await()
        connectionRecovery.withIdentityChange { }
        advanceUntilIdle()
        val cancelled = checkNotNull(sut.connectionEditor.value)
        assertFalse(cancelled.busy)
        assertEquals(null, cancelled.owner)
        sut.retryRecoveryConnection()
        advanceUntilIdle()
        assertTrue(sut.connectionEditor.value?.owner != null && sut.connectionEditor.value?.owner !== originalOwner)
        verify(backupRepo).performFullRestoreFromLatestBackup(any(), anyOrNull())
    }

    private suspend fun stubWalletExists() {
        whenever(walletRepo.walletExists()).thenReturn(true)
        walletState.value = walletState.value.copy(walletExists = true)
    }

    @Test
    fun `the wallet hears of the server after a replay and after one is saved`() = test {
        whenever(lightningRepo.validateElectrumServer(any())).thenReturn(Result.success(Unit))
        val settings = stubSettingsUpdate()
        whenever(settingsStore.data).thenReturn(settings)

        sut.openConnectionRecovery()
        advanceUntilIdle()
        verify(onchainStarter).compareServer()

        sut.editRecoveryElectrum("ssl://electrum.example.com:50002")
        sut.saveRecoveryConnection()
        advanceUntilIdle()
        val order = inOrder(onchainStarter, lightningRepo)
        order.verify(lightningRepo).validateElectrumServer(any())
        order.verify(onchainStarter).compareServer()
        verify(onchainStarter, times(2)).compareServer()
        assertEquals("ssl://electrum.example.com:50002", settings.value.electrumServer)
        assertTrue(checkNotNull(sut.connectionEditor.value).saved)
    }

    @Test
    fun `the wallet hears of the server when a connection is tried again, before the restore`() = test {
        sut.openConnectionRecovery()
        advanceUntilIdle()
        clearInvocations(onchainStarter)

        sut.retryRecoveryConnection()
        advanceUntilIdle()

        inOrder(onchainStarter, backupRepo) {
            verify(onchainStarter).compareServer()
            verify(backupRepo).performFullRestoreFromLatestBackup(any(), anyOrNull())
        }
        verify(onchainStarter).compareServer()
    }

    @Test
    fun `onProceedWithoutRestore should exit failed backup restore`() = test {
        val testError = AppError("restore failed")
        whenever(
            backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())
        ).thenReturn(Result.failure(testError))
        sut.restoreWallet("mnemonic", "passphrase")
        walletState.value = walletState.value.copy(walletExists = true)
        advanceUntilIdle()
        assertEquals(RestoreState.BackupFailed(1, hasPendingWalletRestore = false), sut.restoreState.value)

        sut.onProceedWithoutRestore()
        advanceUntilIdle()

        assertEquals(RestoreState.Settled, sut.restoreState.value)
    }

    @Test
    fun `proceed cannot dismiss pending wallet recovery`() = test {
        whenever(backupRepo.hasPendingWalletRestore()).thenReturn(true)
        walletState.value = walletState.value.copy(walletExists = true)
        advanceUntilIdle()
        val pendingState = sut.restoreState.value

        repeat(3) {
            sut.onProceedWithoutRestore()
            advanceUntilIdle()
        }

        assertEquals(pendingState, sut.restoreState.value)
    }

    @Test
    fun `completed wallet restore retains failed categories without waiting for optional identity activation`() = test {
        val release = CompletableDeferred<Unit>()
        val failedCategories = setOf(BackupCategory.SETTINGS, BackupCategory.WIDGETS)
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull()))
            .thenReturn(Result.success(failedCategories))
        whenever(pubkyRepo.initialize()).doSuspendableAnswer {
            release.await()
            Result.success(Unit)
        }
        try {
            sut.onRestoreRetry()
            runCurrent()
            assertEquals(RestoreState.Completed(failedCategories), sut.restoreState.value)
            verify(pubkyRepo).scheduleInitializationAfterRestore()
            verify(pubkyRepo, never()).initialize()
            verify(backupRepo).setRestorePending(false)
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun `most recent backup restore preserves failed categories while identity activates separately`() = test {
        val failedCategories = setOf(BackupCategory.METADATA)
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull()))
            .thenReturn(Result.success(failedCategories))
        whenever(pubkyRepo.initialize()).doSuspendableAnswer { throw AppError("identity unavailable") }

        sut.restoreWallet("mnemonic", "passphrase")
        walletState.value = walletState.value.copy(walletExists = true)
        advanceUntilIdle()

        assertEquals(RestoreState.Completed(failedCategories), sut.restoreState.value)
        verify(pubkyRepo).scheduleInitializationAfterRestore()
        verify(pubkyRepo, never()).initialize()
    }

    @Test
    fun `proceed rechecks safety markers after an optional restore failure`() = test {
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull()))
            .thenReturn(Result.failure(AppError("metadata cache unavailable")))
        sut.onRestoreRetry()
        advanceUntilIdle()
        assertEquals(RestoreState.BackupFailed(1, hasPendingWalletRestore = false), sut.restoreState.value)
        sut.onRestoreRetry()
        advanceUntilIdle()
        assertEquals(RestoreState.BackupFailed(2, hasPendingWalletRestore = false), sut.restoreState.value)
        verify(pubkyRepo, never()).scheduleInitializationAfterRestore()

        whenever(backupRepo.hasPendingWalletRestore()).thenReturn(true)
        sut.onProceedWithoutRestore()
        advanceUntilIdle()
        assertTrue(sut.restoreState.value is RestoreState.BackupFailed)

        whenever(backupRepo.hasPendingWalletRestore()).thenReturn(false)
        sut.onProceedWithoutRestore()
        advanceUntilIdle()
        assertEquals(RestoreState.Settled, sut.restoreState.value)
        // The restore may have stored the credentials before it failed
        verify(pubkyRepo).scheduleInitializationAfterRestore()
        verify(backupRepo, times(2)).performFullRestoreFromLatestBackup(any(), anyOrNull())
    }

    @Test
    fun `failed safety marker inspection keeps restore failure closed`() = test {
        whenever(
            backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())
        ).thenReturn(Result.failure(AppError("offline")))
        whenever(backupRepo.hasPendingWalletRestore()).doSuspendableAnswer { throw AppError("keychain unavailable") }
        sut.onRestoreRetry()
        advanceUntilIdle()
        assertEquals(RestoreState.BackupFailed(1), sut.restoreState.value)
        sut.onProceedWithoutRestore()
        advanceUntilIdle()
        assertEquals(RestoreState.BackupFailed(1), sut.restoreState.value)
    }

    @Test
    fun `overlapping backup retries perform one restore`() = test {
        val finishRestore = CompletableDeferred<Unit>()
        var calls = 0
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())).doSuspendableAnswer {
            calls++
            finishRestore.await()
            Result.success(emptySet())
        }
        sut.onRestoreRetry()
        sut.onRestoreRetry()
        runCurrent()
        try {
            assertEquals(1, calls)
            assertEquals(RestoreState.InProgress.Metadata, sut.restoreState.value)
        } finally {
            finishRestore.complete(Unit)
        }
        advanceUntilIdle()
        assertEquals(RestoreState.Completed(), sut.restoreState.value)
    }

    @Test
    fun `pending wallet restore is offered after wallet state reloads`() = test {
        whenever(backupRepo.hasPendingWalletRestore()).thenReturn(true)

        walletState.value = walletState.value.copy(walletExists = true)
        advanceUntilIdle()

        assertEquals(RestoreState.BackupFailed(1), sut.restoreState.value)
        verify(backupRepo, never()).performFullRestoreFromLatestBackup(any(), anyOrNull())
    }

    @Test
    fun `cancelled wallet restore retry clears transient backup gate`() = test {
        whenever(backupRepo.hasPendingWalletRestore()).thenReturn(true)
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull()))
            .thenReturn(Result.failure(CancellationException("cancelled")))
        walletState.value = walletState.value.copy(walletExists = true)
        advanceUntilIdle()

        val job = sut.onRestoreRetry()
        job.join()

        assertTrue(job.isCancelled)
        verify(backupRepo).setRestorePending(true)
        verify(backupRepo).setRestorePending(false)
    }

    @Test
    fun `restore state should transition as expected`() = test {
        whenever(
            backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())
        ).thenReturn(Result.success(emptySet()))
        assertEquals(RestoreState.Initial, sut.restoreState.value)

        sut.restoreWallet("mnemonic", "passphrase")
        assertEquals(RestoreState.InProgress.Wallet, sut.restoreState.value)

        walletState.value = walletState.value.copy(walletExists = true)
        assertEquals(RestoreState.Completed(), sut.restoreState.value)

        sut.onRestoreContinue()
        assertEquals(RestoreState.Settled, sut.restoreState.value)
    }

    @Test
    fun `restore should hold ordinary backups from its start until it completes`() = test {
        whenever(walletRepo.restoreWallet(any(), anyOrNull())).thenReturn(Result.success(Unit))
        whenever(
            backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())
        ).thenReturn(Result.success(emptySet()))

        sut.restoreWallet("mnemonic", "passphrase")

        // The settings change from here, so the gate must already be closed.
        verify(backupRepo).setRestorePending(true)
        verify(backupRepo, never()).setRestorePending(false)

        walletState.value = walletState.value.copy(walletExists = true)
        advanceUntilIdle()

        assertEquals(RestoreState.Completed(), sut.restoreState.value)
        inOrder(backupRepo) {
            verify(backupRepo).setRestorePending(true)
            verify(backupRepo).setRestorePending(false)
        }
    }

    @Test
    fun `restore should release ordinary backups when the wallet is never created`() = test {
        whenever(walletRepo.restoreWallet(any(), anyOrNull()))
            .thenReturn(Result.failure(AppError("restore failed")))

        sut.restoreWallet("mnemonic", "passphrase")
        advanceUntilIdle()

        // Nothing reaches the restore itself, so the gate would otherwise hold until it expires.
        verify(backupRepo).setRestorePending(false)
    }

    @Test
    fun `an import that a wipe ends is not marked as done`() = test {
        whenever(migrationService.isMigrationChecked()).thenReturn(false)
        whenever(migrationService.hasRNWalletData()).thenReturn(true)
        whenever(migrationService.migrateFromReactNative()).doSuspendableAnswer { awaitCancellation() }
        val importing = createViewModel()
        advanceUntilIdle()
        assertTrue(importing.isCheckingRNMigration.value)

        connectionRecovery.takeOverIdentity(30.seconds) { }

        verify(migrationService, never()).markMigrationChecked()
    }

    @Test
    fun `a restore that a wipe ends holds nothing back afterwards`() = test {
        whenever(walletRepo.restoreWallet(any(), anyOrNull())).doSuspendableAnswer {
            throw CancellationException("Wallet wipe started")
        }

        launch { sut.restoreWallet("mnemonic", "passphrase") }.join()

        verify(backupRepo).setRestorePending(true)
        verify(backupRepo).setRestorePending(false)
        assertFalse(sut.isSettingUpWallet.value)
    }

    @Test
    fun `backup restore should reinitialize pubky state after metadata restore`() = test {
        whenever(
            backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())
        ).thenReturn(Result.success(emptySet()))

        sut.restoreWallet("mnemonic", "passphrase")
        walletState.value = walletState.value.copy(walletExists = true)
        advanceUntilIdle()

        verify(pubkyRepo).scheduleInitializationAfterRestore()
    }

    @Test
    fun `an import ends at the wallet`() = test {
        whenever(migrationService.isMigrationChecked()).thenReturn(false)
        whenever(migrationService.hasRNWalletData()).thenReturn(true)
        val finishImport = CompletableDeferred<Unit>()
        whenever { migrationService.migrateFromReactNative() }.doSuspendableAnswer { finishImport.await() }
        val viewModel = createViewModel()
        advanceUntilIdle()
        assertTrue(viewModel.isCheckingRNMigration.value)

        stubWalletExists()
        finishImport.complete(Unit)
        advanceUntilIdle()

        assertFalse(viewModel.isCheckingRNMigration.value)
        assertTrue(viewModel.walletExists)
        verify(walletRepo).loadFromCache()
    }

    @Test
    fun `an import that fails after the words are stored opens the wallet`() = test {
        whenever(migrationService.isMigrationChecked()).thenReturn(false)
        whenever(migrationService.hasRNWalletData()).thenReturn(true)
        whenever { migrationService.migrateFromReactNative() }.doSuspendableAnswer {
            stubWalletExists()
            error("no PIN")
        }

        val viewModel = createViewModel()
        advanceUntilIdle()

        assertFalse(viewModel.isCheckingRNMigration.value)
        assertTrue(viewModel.walletExists)
        verify(walletRepo).setWalletExistsState()
        verify(migrationService).markMigrationChecked()
    }

    @Test
    fun `an import that fails before the words are stored ends at the onboarding`() = test {
        whenever(migrationService.isMigrationChecked()).thenReturn(false)
        whenever(migrationService.hasRNWalletData()).thenReturn(true)
        whenever { migrationService.migrateFromReactNative() }.doSuspendableAnswer { error("no words") }

        val viewModel = createViewModel()
        advanceUntilIdle()

        assertFalse(viewModel.isCheckingRNMigration.value)
        assertFalse(viewModel.walletExists)
        verify(migrationService).markMigrationChecked()
    }

    /** Ends an import, and lets the main thread collect a state from before it right after the wallet was found. */
    private suspend fun TestScope.importWithOlderStateCollectedLate(endImport: () -> Unit) {
        whenever(migrationService.isMigrationChecked()).thenReturn(false)
        whenever(migrationService.hasRNWalletData()).thenReturn(true)
        val finishImport = CompletableDeferred<Unit>()
        whenever { migrationService.migrateFromReactNative() }.doSuspendableAnswer {
            finishImport.await()
            endImport()
        }
        val mainThread = TestCoroutineScheduler()
        Dispatchers.setMain(StandardTestDispatcher(mainThread))
        val viewModel = createViewModel()
        mainThread.runCurrent()
        advanceUntilIdle()
        assertTrue(viewModel.isCheckingRNMigration.value)

        whenever(walletRepo.walletExists()).thenReturn(true)
        walletState.value = WalletState(onchainAddress = "older", walletExists = false)
        val observer = Snapshot.registerGlobalWriteObserver { mainThread.runCurrent() }
        try {
            finishImport.complete(Unit)
            advanceUntilIdle()
        } finally {
            observer.dispose()
        }

        assertFalse(viewModel.isCheckingRNMigration.value)
        assertFalse(viewModel.walletExists)
    }

    @Test
    fun `an older wallet state collected late does not skip the cache of an imported wallet`() = test {
        importWithOlderStateCollectedLate(endImport = {})

        verify(walletRepo).loadFromCache()
    }

    @Test
    fun `an older wallet state collected late reports no failed import of a wallet that opens`() = test {
        ToastEventBus.events.test {
            importWithOlderStateCollectedLate(endImport = { error("no PIN") })

            expectNoEvents()
        }
        verify(walletRepo).loadFromCache()
    }

    @Test
    fun `an import without a network still ends at the wallet`() = test {
        whenever(migrationService.isMigrationChecked()).thenReturn(false)
        whenever(migrationService.hasRNWalletData()).thenReturn(true)
        stubWalletExists()
        isOnline.value = ConnectivityState.DISCONNECTED

        val viewModel = createViewModel()
        advanceUntilIdle()

        assertFalse(viewModel.isCheckingRNMigration.value)
        assertTrue(viewModel.walletExists)
    }

    private fun stubSettingsUpdate(): MutableStateFlow<SettingsData> {
        val settingsData = MutableStateFlow(SettingsData())
        whenever { settingsStore.update(any()) }.thenAnswer {
            val transform = it.getArgument<(SettingsData) -> SettingsData>(0)
            settingsData.value = transform(settingsData.value)
            Unit
        }
        return settingsData
    }

    @Test
    fun `leaving recovery editor during required restore does not cancel the coordinator`() = test {
        val restoring = CompletableDeferred<Unit>()
        val releaseRestore = CompletableDeferred<Unit>()
        whenever(backupRepo.hasPendingWalletRestore()).thenReturn(true)
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())).doSuspendableAnswer {
            restoring.complete(Unit)
            releaseRestore.await()
            Result.success(emptySet())
        }
        sut.openConnectionRecovery()
        advanceUntilIdle()
        sut.retryRecoveryConnection()
        restoring.await()
        sut.closeConnectionRecovery()
        assertEquals(null, sut.connectionEditor.value)
        releaseRestore.complete(Unit)
        advanceUntilIdle()
        assertEquals(RestoreState.Completed(), sut.restoreState.value)
        verify(backupRepo).performFullRestoreFromLatestBackup(any(), anyOrNull())
    }

    @Test
    fun `unavailable correction on restart is a reachable fail closed restore error`() = test {
        whenever(
            recoveryKeychain.loadString(WalletConnectionRecovery.KEY, 0)
        ).thenAnswer { throw AppError("unavailable") }
        sut.openConnectionRecovery()
        advanceUntilIdle()
        assertFalse(checkNotNull(sut.connectionEditor.value).busy)
        assertEquals("unavailable", sut.connectionEditor.value?.error)
        assertEquals(null, sut.connectionEditor.value?.owner)
    }

    @Test
    fun `connection recovery outer retry applies saved settings after editor closes`() = test {
        val stored = MutableStateFlow(SettingsData())
        var record: String? = null
        whenever(settingsStore.data).thenReturn(stored)
        whenever(settingsStore.update(any())).doSuspendableAnswer {
            stored.value = it.getArgument<(SettingsData) -> SettingsData>(0)(stored.value)
        }
        whenever(recoveryKeychain.loadString(WalletConnectionRecovery.KEY, 0)).thenAnswer { record }
        whenever(recoveryKeychain.upsertString(any(), any(), any())).thenAnswer {
            record = it.getArgument(1)
            Unit
        }
        whenever(lightningRepo.validateElectrumServer(any())).thenReturn(Result.success(Unit))
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull()))
            .thenReturn(Result.success(emptySet()))
        sut.openConnectionRecovery()
        advanceUntilIdle()
        sut.editRecoveryElectrum("ssl://corrected.example:50002")
        sut.saveRecoveryConnection()
        advanceUntilIdle()
        sut.closeConnectionRecovery()
        sut.onRestoreRetry()
        advanceUntilIdle()
        assertEquals("ssl://corrected.example:50002", stored.value.electrumServer)
        verify(backupRepo).performFullRestoreFromLatestBackup(any(), anyOrNull())
        assertEquals(RestoreState.Completed(), sut.restoreState.value)
    }

    @Test
    fun `connection recovery cancellation preserves wallet state observation`() = test {
        val restoring = CompletableDeferred<Unit>()
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())).doSuspendableAnswer {
            restoring.complete(Unit)
            awaitCancellation()
        }
        sut.restoreWallet("mnemonic", "passphrase")
        walletState.value = walletState.value.copy(walletExists = true)
        restoring.await()
        connectionRecovery.withIdentityChange { }
        walletState.value = walletState.value.copy(walletExists = false)
        runCurrent()
        assertFalse(sut.walletExists)
    }

    @Test
    fun `connection recovery cancelled restore does not strand a newly created wallet`() = test {
        val restoring = CompletableDeferred<Unit>()
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())).doSuspendableAnswer {
            restoring.complete(Unit)
            awaitCancellation()
        }
        sut.restoreWallet("mnemonic", "passphrase")
        walletState.value = walletState.value.copy(walletExists = true)
        restoring.await()
        connectionRecovery.withIdentityChange { }
        walletState.value = walletState.value.copy(walletExists = false)
        runCurrent()
        whenever(walletRepo.createWallet(anyOrNull())).thenReturn(Result.success(Unit))
        sut.createWallet(null)
        walletState.value = walletState.value.copy(walletExists = true)
        runCurrent()
        assertEquals(RestoreState.Initial, sut.restoreState.value)
        assertTrue(walletGate.state.value.isOpen)
    }

    private suspend fun stubRecoveryRecord(): MutableStateFlow<SettingsData> {
        val stored = MutableStateFlow(SettingsData())
        var record: String? = null
        whenever(settingsStore.data).thenReturn(stored)
        whenever(settingsStore.update(any())).doSuspendableAnswer {
            stored.value = it.getArgument<(SettingsData) -> SettingsData>(0)(stored.value)
        }
        whenever(recoveryKeychain.loadString(WalletConnectionRecovery.KEY, 0)).thenAnswer { record }
        whenever(recoveryKeychain.upsertString(any(), any(), any())).thenAnswer {
            record = it.getArgument(1)
            Unit
        }
        whenever(recoveryKeychain.delete(WalletConnectionRecovery.KEY, 0)).thenAnswer {
            record = null
            Unit
        }
        whenever(lightningRepo.validateElectrumServer(any())).thenReturn(Result.success(Unit))
        return stored
    }

    @Test
    fun `backup only retry with saved correction counts one retry`() = test {
        stubRecoveryRecord()
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull()))
            .thenReturn(Result.failure(AppError("restore completion unavailable")))
        sut.onRestoreRetry()
        advanceUntilIdle()
        assertEquals(RestoreState.BackupFailed(1, hasPendingWalletRestore = false), sut.restoreState.value)
        sut.openConnectionRecovery()
        advanceUntilIdle()
        sut.editRecoveryElectrum("ssl://corrected.example:50002")
        sut.saveRecoveryConnection()
        advanceUntilIdle()
        sut.closeConnectionRecovery()

        sut.onRestoreRetry()
        advanceUntilIdle()

        assertEquals(RestoreState.BackupFailed(2, hasPendingWalletRestore = false), sut.restoreState.value)
    }

    private suspend fun TestScope.savePendingCorrection(url: String = "ssl://corrected.example:50002") {
        sut.openConnectionRecovery()
        advanceUntilIdle()
        sut.editRecoveryElectrum(url)
        sut.saveRecoveryConnection()
        advanceUntilIdle()
        sut.closeConnectionRecovery()
    }

    private suspend fun TestScope.preparePendingCorrection() {
        stubRecoveryRecord()
        whenever(recoveryKeychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
        whenever(backupRepo.hasPendingWalletRestore()).thenReturn(true)
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull()))
            .thenReturn(Result.failure(AppError("vss down")))
        walletState.value = walletState.value.copy(walletExists = true)
        advanceUntilIdle()
        savePendingCorrection()
    }

    @Test
    fun `connection retry keeps the wallet closed while required download is pending`() = test {
        preparePendingCorrection()
        val finishRestore = CompletableDeferred<Unit>()
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())).doSuspendableAnswer {
            finishRestore.await()
            Result.success(emptySet())
        }

        sut.onRestoreRetry()
        runCurrent()
        try {
            assertEquals(RestoreState.InProgress.Metadata, sut.restoreState.value)
            assertFalse(walletGate.state.value.isOpen)
        } finally {
            finishRestore.complete(Unit)
        }
        advanceUntilIdle()
        assertEquals(RestoreState.Completed(), sut.restoreState.value)
        assertTrue(walletGate.state.value.isOpen)
    }

    @Test
    fun `a correction is kept while the required restore is pending, and gone once it completed`() = test {
        preparePendingCorrection()
        sut.onRestoreRetry()
        advanceUntilIdle()
        assertNotNull(recoveryKeychain.loadString(WalletConnectionRecovery.KEY, 0))

        whenever(recoveryKeychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(false)
        whenever(backupRepo.hasPendingWalletRestore()).thenReturn(false)
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull()))
            .thenReturn(Result.success(emptySet()))
        sut.onRestoreRetry()
        advanceUntilIdle()
        assertNull(recoveryKeychain.loadString(WalletConnectionRecovery.KEY, 0))
    }

    @Test
    fun `a correction is not replayed over later settings once the user went on without the restore`() = test {
        val stored = stubRecoveryRecord()
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull()))
            .thenReturn(Result.failure(AppError("restore completion unavailable")))
        walletState.value = walletState.value.copy(walletExists = true)
        sut.onRestoreRetry()
        advanceUntilIdle()
        savePendingCorrection()
        sut.onProceedWithoutRestore()
        advanceUntilIdle()
        assertEquals(RestoreState.Settled, sut.restoreState.value)
        assertEquals("ssl://corrected.example:50002", stored.value.electrumServer)
        settingsStore.update { it.copy(electrumServer = "ssl://later-settings.example:50002") }

        connectionRecovery.withCurrentWallet { it.replay() }

        assertEquals("ssl://later-settings.example:50002", stored.value.electrumServer)
    }
}
