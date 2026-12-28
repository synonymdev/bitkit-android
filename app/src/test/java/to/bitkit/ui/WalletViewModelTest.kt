package to.bitkit.ui

import android.app.Activity
import android.content.Context
import androidx.lifecycle.viewModelScope
import app.cash.turbine.test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.lightningdevkit.ldknode.ChannelDataMigration
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.App
import to.bitkit.CurrentActivity
import to.bitkit.R
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.WalletChangeStillRunning
import to.bitkit.data.WalletConnectionRecovery
import to.bitkit.data.WalletResetRecovery
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.KeychainError
import to.bitkit.data.keychain.hasPendingWalletRestore
import to.bitkit.models.BackupCategory
import to.bitkit.models.BalanceState
import to.bitkit.models.NodeLifecycleState
import to.bitkit.onchain.OnchainSyncReason
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.BlocktankRepo
import to.bitkit.repositories.ConnectivityRepo
import to.bitkit.repositories.ConnectivityState
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.NodeStartYieldedToStopError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySwapsRouteRepo
import to.bitkit.repositories.RestoredPubkySwaps
import to.bitkit.repositories.SyncSource
import to.bitkit.repositories.WalletRepo
import to.bitkit.repositories.WalletState
import to.bitkit.security.WipeCoordinator
import to.bitkit.security.WipeReason
import to.bitkit.security.WipeState
import to.bitkit.services.MigrationService
import to.bitkit.services.NodeServiceFgState
import to.bitkit.services.PendingChannelMigration
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.connectionRecoveryFixture
import to.bitkit.test.idleOnchainStarter
import to.bitkit.test.idleSparkRepo
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.usecases.WalletAlreadyExists
import to.bitkit.utils.AppError
import to.bitkit.viewmodels.RestoreState
import to.bitkit.viewmodels.WalletViewModel
import to.bitkit.viewmodels.canProceedWithoutRestore
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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

    private val lightningState = MutableStateFlow(LightningState())
    private val walletState = MutableStateFlow(WalletState())
    private val balanceState = MutableStateFlow(BalanceState())
    private val isRecoveryMode = MutableStateFlow(false)
    private val isWiping = MutableStateFlow(false)
    private val isOnline = MutableStateFlow(ConnectivityState.CONNECTED)
    private val wipeState = MutableStateFlow<WipeState>(WipeState.Idle)

    /** Mirrors the wait before `WalletViewModel` retries a start that failed once, on a returning network. */
    private val startRetryBackoffMs = 2_000L

    private val activity = mock<Activity>()
    private val nodeServiceFgState = NodeServiceFgState()

    @After
    fun tearDown() {
        App.currentActivity = null
    }

    @Before
    fun setUp() = runBlocking {
        App.currentActivity = CurrentActivity().also { it.onActivityStarted(activity) }
        whenever(context.getString(any())).thenReturn("")
        whenever(walletRepo.walletState).thenReturn(walletState)
        whenever(backupRepo.isWiping).thenReturn(isWiping)
        whenever(walletRepo.checkWalletAvailable()).thenReturn(Result.success(Unit))
        whenever(walletRepo.refreshReceiveState()).thenReturn(Result.success(Unit))
        whenever(lightningRepo.lightningState).thenReturn(lightningState)
        whenever(lightningRepo.stop()).thenReturn(Result.success(Unit))
        whenever(migrationService.isMigrationChecked()).thenReturn(true)
        whenever(migrationService.isChannelRecoveryChecked()).thenReturn(true)
        whenever(migrationService.isRestoringFromRNRemoteBackup).thenReturn(MutableStateFlow(false))
        whenever(migrationService.isShowingMigrationLoading).thenReturn(MutableStateFlow(false))
        whenever(migrationService.tryFetchMigrationPeersFromBackup()).thenReturn(emptyList())
        whenever { migrationService.getRNRemoteBackupTimestamp() }.thenReturn(null)
        whenever { backupRepo.hasPendingWalletRestore() }.thenReturn(false)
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
        nodeServiceFgState = nodeServiceFgState,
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
        verify(migrationService).markMigrationChecked()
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
        verify(lightningRepo, never()).setInitNodeLifecycleState()
    }

    @Test
    fun `setInitNodeLifecycleState should call lightningRepo`() = test {
        sut.setInitNodeLifecycleState()
        verify(lightningRepo).setInitNodeLifecycleState()
    }

    @Test
    fun `refreshState asks for savings, and the node only while it runs`() = test {
        whenever(walletRepo.syncNodeAndWallet(any())).thenReturn(Result.success(Unit))

        sut.refreshState()
        advanceUntilIdle()
        verify(onchainStarter).requestSync(OnchainSyncReason.PULL_TO_REFRESH)
        verify(walletRepo, never()).syncNodeAndWallet(any())

        lightningState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        sut.refreshState()
        advanceUntilIdle()
        verify(onchainStarter, times(2)).requestSync(OnchainSyncReason.PULL_TO_REFRESH)
        verify(walletRepo).syncNodeAndWallet()
    }

    @Test
    fun `refreshReceiveState should refresh receive state`() = test {
        sut.refreshReceiveState()

        verify(blocktankRepo).refreshInfo()
        verify(walletRepo).refreshReceiveState()
    }

    @Test
    fun `pull to refresh ends with the sync of savings while the node's hangs, and needs no node`() = test {
        val synced = CompletableDeferred<Result<Unit>>()
        whenever(onchainStarter.sync(any())).doSuspendableAnswer { synced.await() }
        whenever(walletRepo.syncNodeAndWallet(any())).doSuspendableAnswer { awaitCancellation() }

        sut.onPullToRefresh()
        advanceUntilIdle()
        assertTrue(sut.isRefreshing.value)
        verify(walletRepo, never()).syncNodeAndWallet(any())

        lightningState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        sut.onPullToRefresh()
        advanceUntilIdle()
        verify(walletRepo).syncNodeAndWallet(SyncSource.MANUAL)
        assertTrue(sut.isRefreshing.value)

        synced.complete(Result.success(Unit))
        advanceUntilIdle()
        assertFalse(sut.isRefreshing.value)
        verify(onchainStarter, times(2)).sync(OnchainSyncReason.PULL_TO_REFRESH)
        // The node's sync that still hangs is the test's own to end
        sut.viewModelScope.cancel()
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
            nodeServiceFgState = nodeServiceFgState,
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
            nodeServiceFgState = nodeServiceFgState,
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

        verify(lightningRepo, never()).setInitNodeLifecycleState()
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
    fun `createWallet should call setInitNodeLifecycleState`() = test {
        whenever(walletRepo.createWallet(anyOrNull())).thenReturn(Result.success(Unit))

        sut.createWallet(null)

        verify(lightningRepo).setInitNodeLifecycleState()
    }

    @Test
    fun `restoreWallet should call walletRepo restoreWallet`() = test {
        whenever(walletRepo.restoreWallet(any(), anyOrNull())).thenReturn(Result.success(Unit))

        sut.restoreWallet("test_mnemonic", null)

        verify(walletRepo).restoreWallet(any(), anyOrNull())
    }

    @Test
    fun `restoreWallet should call setInitNodeLifecycleState`() = test {
        whenever(walletRepo.restoreWallet(any(), anyOrNull())).thenReturn(Result.success(Unit))

        sut.restoreWallet("test_mnemonic", null)

        verify(lightningRepo).setInitNodeLifecycleState()
    }

    @Test
    fun `restoreWallet should release the received sheet hold when the restore fails`() = test {
        whenever(walletRepo.restoreWallet(any(), anyOrNull())).thenReturn(Result.failure(AppError("restore failed")))
        val settingsData = stubSettingsUpdate()

        sut.restoreWallet("test_mnemonic", null)
        advanceUntilIdle()

        assertFalse(settingsData.value.pendingRestoreActivitySeen)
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
        whenever(backupRepo.getLatestBackupTime()).thenReturn(1uL)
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
    fun `onRestoreContinue should request address type pruning`() = test {
        val settingsData = stubSettingsUpdate()

        sut.onRestoreContinue()
        advanceUntilIdle()

        assertTrue(settingsData.value.pendingRestoreAddressTypePrune)
    }

    @Test
    fun `onRestoreContinue should skip address type pruning when backup had monitored types`() = test {
        whenever(settingsStore.restoredMonitoredTypesFromBackup).thenReturn(true)
        val settingsData = stubSettingsUpdate()

        sut.onRestoreContinue()
        advanceUntilIdle()

        assertFalse(settingsData.value.pendingRestoreAddressTypePrune)
    }

    @Test
    fun `onRestoreContinue should not arm the received sheet hold, the restore already did`() = test {
        // Regression: arming it here left the node replaying historical txs before the hold existed.
        val settingsData = stubSettingsUpdate()

        sut.onRestoreContinue()
        advanceUntilIdle()

        assertFalse(settingsData.value.pendingRestoreActivitySeen)
    }

    @Test
    fun `restores swap routes once a wallet restore completes`() = test {
        whenever(pubkySwapsRouteRepo.isEnabled).thenReturn(true)
        whenever(pubkySwapsRouteRepo.restoredSwaps())
            .thenReturn(flowOf(RestoredPubkySwaps(listOf("swap"), emptyList())))
        whenever(pubkySwapsRouteRepo.awaitClaim(eq("swap"), any(), anyOrNull())).thenReturn(Result.success("txid"))
        whenever(context.getString(any())).thenReturn("text")
        whenever(backupRepo.getLatestBackupTime()).thenReturn(1uL)
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())).thenReturn(
            Result.success(emptySet())
        )
        lightningState.value = lightningState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)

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
        whenever(backupRepo.getLatestBackupTime()).thenReturn(1uL)
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())).thenReturn(
            Result.success(emptySet())
        )
        lightningState.value = lightningState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)

        sut.restoreWallet("mnemonic", "passphrase")
        walletState.value = walletState.value.copy(walletExists = true)
        advanceUntilIdle()

        verify(pubkySwapsRouteRepo).awaitClaim(eq("swap"), any(), anyOrNull())
        verify(context, never()).getString(R.string.wallet__swap_route_restored_title)
    }

    @Test
    fun `leaves swap routes alone after a restore while they are off`() = test {
        whenever(pubkySwapsRouteRepo.isEnabled).thenReturn(false)
        whenever(backupRepo.getLatestBackupTime()).thenReturn(1uL)
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())).thenReturn(
            Result.success(emptySet())
        )
        lightningState.value = lightningState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)

        sut.restoreWallet("mnemonic", "passphrase")
        walletState.value = walletState.value.copy(walletExists = true)
        advanceUntilIdle()

        assertEquals(RestoreState.Completed(emptySet()), sut.restoreState.value)
        verify(pubkySwapsRouteRepo, never()).restoredSwaps()
    }

    @Test
    fun `failed backup restore can retry without restarting node`() = test {
        val testError = AppError("restore failed")
        whenever(backupRepo.getLatestBackupTime()).thenReturn(1uL)
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())).thenReturn(
            Result.failure(testError),
            Result.success(emptySet()),
        )
        lightningState.value = lightningState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        sut.restoreWallet("mnemonic", "passphrase")
        walletState.value = walletState.value.copy(walletExists = true)
        advanceUntilIdle()
        assertEquals(RestoreState.BackupFailed(1, hasPendingWalletRestore = false), sut.restoreState.value)

        sut.onBackupRestoreRetry()
        advanceUntilIdle()

        assertEquals(RestoreState.Completed(), sut.restoreState.value)
        verify(backupRepo, times(2)).performFullRestoreFromLatestBackup(any(), anyOrNull())
        verify(lightningRepo, never()).restartNode(anyOrNull(), any(), any(), anyOrNull())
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
        sut.saveRecoveryConnection(electrum = true)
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
        verify(lightningRepo, never()).restartNode(anyOrNull(), any(), any(), anyOrNull())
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
        sut.saveRecoveryConnection(electrum = true)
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
    fun `ordinary startup failure can proceed only after affirmative marker clearance`() = test {
        whenever(
            lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull())
        ).thenReturn(Result.failure(AppError("storage unavailable")))
        repeat(2) {
            sut.onRestoreRetry()
            advanceUntilIdle()
        }
        val failure = checkNotNull(sut.connectionStartupError.value)
        assertEquals(2, sut.restoreState.value.retryCount())
        assertTrue(canProceedWithoutRestore(sut.restoreState.value, failure.canProceedWithoutRestore))
        var dismissed = 0
        sut.onProceedWithoutRestore { dismissed++ }
        advanceUntilIdle()
        assertEquals(1, dismissed)
        assertEquals(null, sut.connectionStartupError.value)
        assertEquals(RestoreState.Settled, sut.restoreState.value)
    }

    @Test
    fun `pending or unreadable markers never grant ordinary startup clearance`() = test {
        whenever(
            lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull())
        ).thenReturn(Result.failure(AppError("storage unavailable")))
        for (unreadable in listOf(false, true)) {
            whenever(backupRepo.hasPendingWalletRestore()).doSuspendableAnswer {
                if (unreadable) throw AppError("keychain unavailable") else true
            }
            sut.onRestoreRetry()
            advanceUntilIdle()
            assertFalse(checkNotNull(sut.connectionStartupError.value).canProceedWithoutRestore)
            var dismissed = false
            sut.onProceedWithoutRestore { dismissed = true }
            advanceUntilIdle()
            assertFalse(dismissed)
        }
        verify(lightningRepo, never()).stop()
    }

    @Test
    fun `failed node stop cannot acknowledge proceeding without restore`() = test {
        whenever(
            lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull())
        ).thenReturn(Result.failure(AppError("storage unavailable")))
        sut.onRestoreRetry()
        advanceUntilIdle()
        val failure = sut.connectionStartupError.value
        lightningState.value = lightningState.value.copy(
            nodeLifecycleState = NodeLifecycleState.ErrorStarting(AppError("storage"))
        )
        whenever(lightningRepo.stop()).thenReturn(Result.failure(AppError("stop persistence failed")))
        var dismissed = false
        sut.onProceedWithoutRestore { dismissed = true }
        advanceUntilIdle()
        assertFalse(dismissed)
        assertEquals(failure, sut.connectionStartupError.value)
    }

    @Test
    fun `marker appearing during proceed delay retains failure and prevents dismissal`() = test {
        whenever(
            lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull())
        ).thenReturn(Result.failure(AppError("storage unavailable")))
        sut.onRestoreRetry()
        advanceUntilIdle()
        val failure = sut.connectionStartupError.value
        lightningState.value = lightningState.value.copy(
            nodeLifecycleState = NodeLifecycleState.ErrorStarting(AppError("storage"))
        )
        var pending = false
        whenever(backupRepo.hasPendingWalletRestore()).doSuspendableAnswer { pending }
        var dismissed = false
        sut.onProceedWithoutRestore { dismissed = true }
        runCurrent()
        pending = true
        advanceUntilIdle()
        assertFalse(dismissed)
        assertEquals(failure?.message, sut.connectionStartupError.value?.message)
        assertFalse(checkNotNull(sut.connectionStartupError.value).canProceedWithoutRestore)
        verify(lightningRepo).stop()
    }

    @Test
    fun `replacement during failure marker read cannot publish old clearance`() = test {
        whenever(
            lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull())
        ).thenReturn(Result.failure(AppError("storage unavailable")))
        var reads = 0
        val reading = CompletableDeferred<Unit>()
        whenever(backupRepo.hasPendingWalletRestore()).doSuspendableAnswer {
            reads++
            if (reads > 1) {
                reading.complete(Unit)
                awaitCancellation()
            }
            false
        }
        ToastEventBus.events.test {
            sut.onRestoreRetry()
            reading.await()
            connectionRecovery.withIdentityChange { }
            advanceUntilIdle()
            assertEquals(null, sut.connectionStartupError.value)
            assertFalse(sut.connectionRetryBusy.value)
            expectNoEvents()
        }
    }

    @Test
    fun `replacement drains proceed stop without old dismissal`() = test {
        whenever(
            lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull())
        ).thenReturn(Result.failure(AppError("storage unavailable")))
        sut.onRestoreRetry()
        advanceUntilIdle()
        val failure = sut.connectionStartupError.value
        lightningState.value = lightningState.value.copy(
            nodeLifecycleState = NodeLifecycleState.ErrorStarting(AppError("storage"))
        )
        val stopping = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(lightningRepo.stop()).doSuspendableAnswer {
            stopping.complete(Unit)
            withContext(NonCancellable) { release.await() }
            Result.success(Unit)
        }
        var dismissed = false
        var replaced = false
        sut.onProceedWithoutRestore { dismissed = true }
        stopping.await()
        val replacement = launch { connectionRecovery.withIdentityChange { replaced = true } }
        runCurrent()
        assertFalse(replaced)
        release.complete(Unit)
        replacement.join()
        advanceUntilIdle()
        assertTrue(replaced)
        assertFalse(dismissed)
        assertEquals(failure, sut.connectionStartupError.value)
        sut.onProceedWithoutRestore { dismissed = true }
        advanceUntilIdle()
        assertFalse(dismissed)
    }

    @Test
    fun `editor retry reports one toast and inline error without stale underlying clearance`() = test {
        whenever(
            lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull())
        ).thenReturn(Result.failure(AppError("storage unavailable")))
        sut.openConnectionRecovery()
        advanceUntilIdle()
        ToastEventBus.events.test {
            sut.retryRecoveryConnection()
            advanceUntilIdle()
            assertEquals("storage unavailable", awaitItem().description)
            expectNoEvents()
            assertEquals("storage unavailable", sut.connectionEditor.value?.error)
            assertFalse(checkNotNull(sut.connectionEditor.value).busy)
            assertTrue(checkNotNull(sut.connectionStartupError.value).canProceedWithoutRestore)
            sut.closeConnectionRecovery()
            assertTrue(checkNotNull(sut.connectionStartupError.value).canProceedWithoutRestore)
        }
    }

    @Test
    fun `editor control and cancellation release busy state without toast or clearance`() = test {
        ToastEventBus.events.test {
            for (error in listOf(NodeStartYieldedToStopError(null), CancellationException("cancelled"))) {
                sut.openConnectionRecovery()
                advanceUntilIdle()
                whenever(lightningRepo.restartNodeAny()).thenReturn(Result.failure(error))
                sut.retryRecoveryConnection()
                advanceUntilIdle()
                assertFalse(checkNotNull(sut.connectionEditor.value).busy)
                assertFalse(sut.connectionRetryBusy.value)
                assertEquals(null, sut.connectionStartupError.value)
                expectNoEvents()
                sut.closeConnectionRecovery()
            }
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
            assertEquals(null, sut.connectionStartupError.value)
            expectNoEvents()
        }
        sut.retryRecoveryConnection()
        advanceUntilIdle()
        val reopened = checkNotNull(sut.connectionEditor.value)
        assertFalse(reopened.busy)
        assertTrue(reopened.owner != null && reopened.owner !== originalOwner)
        verify(lightningRepo, never()).restartNode(anyOrNull(), any(), any(), anyOrNull())
    }

    @Test
    fun `each real keychain restore marker separately denies startup clearance`() = test {
        whenever(
            lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull())
        ).thenReturn(Result.failure(AppError("storage unavailable")))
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
            assertEquals(pending.isEmpty(), checkNotNull(sut.connectionStartupError.value).canProceedWithoutRestore)
        }
    }

    @Test
    fun `unavailable final marker read revokes proceed without dismissing`() = test {
        whenever(
            lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull())
        ).thenReturn(Result.failure(AppError("storage unavailable")))
        sut.onRestoreRetry()
        advanceUntilIdle()
        lightningState.value = lightningState.value.copy(
            nodeLifecycleState = NodeLifecycleState.ErrorStarting(AppError("storage"))
        )
        var reads = 0
        whenever(backupRepo.hasPendingWalletRestore()).doSuspendableAnswer {
            if (++reads > 1) throw AppError("keychain unavailable")
            false
        }
        var dismissed = false
        sut.onProceedWithoutRestore { dismissed = true }
        advanceUntilIdle()
        assertFalse(dismissed)
        assertFalse(checkNotNull(sut.connectionStartupError.value).canProceedWithoutRestore)
    }

    @Test
    fun `admitted editor cancellation permits explicit fresh owner capture`() = test {
        val starting = CompletableDeferred<Unit>()
        whenever(lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull())).doSuspendableAnswer {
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
        verify(lightningRepo, times(1)).restartNode(anyOrNull(), any(), any(), anyOrNull())
    }

    @Test
    fun `newer retry prevents held older failure from publishing`() = test {
        walletState.value = walletState.value.copy(walletExists = true)
        advanceUntilIdle()
        whenever(
            lightningRepo.startAny()
        )
            .thenReturn(Result.failure(AppError("older failure")))
        whenever(lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull())).thenReturn(Result.success(Unit))
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var first = true
        whenever(backupRepo.hasPendingWalletRestore()).doSuspendableAnswer {
            if (first) {
                first = false
                reading.complete(Unit)
                release.await()
            }
            false
        }
        ToastEventBus.events.test {
            sut.start()
            reading.await()
            sut.onRestoreRetry()
            runCurrent()
            release.complete(Unit)
            advanceUntilIdle()
            assertEquals(null, sut.connectionStartupError.value)
            expectNoEvents()
        }
    }

    @Test
    fun `control failure retry has no ordinary toast or clearance`() = test {
        ToastEventBus.events.test {
            for (error in listOf(NodeStartYieldedToStopError(null), CancellationException("cancelled"))) {
                whenever(lightningRepo.restartNodeAny()).thenReturn(Result.failure(error))
                sut.onRestoreRetry()
                advanceUntilIdle()
                assertEquals(null, sut.connectionStartupError.value)
                assertFalse(sut.connectionRetryBusy.value)
                expectNoEvents()
            }
        }
    }

    @Test
    fun `unknown restore state is not affirmative proceed permission`() {
        assertFalse(canProceedWithoutRestore(RestoreState.Initial, null))
        assertFalse(canProceedWithoutRestore(RestoreState.Retry(2), null))
        assertFalse(canProceedWithoutRestore(RestoreState.BackupFailed(2), null))
        assertTrue(canProceedWithoutRestore(RestoreState.BackupFailed(2, false), null))
        assertFalse(canProceedWithoutRestore(RestoreState.BackupFailed(2, false), false))
        assertTrue(canProceedWithoutRestore(RestoreState.Retry(2), true))
    }

    private suspend fun LightningRepo.startAny() = start(
        any(),
        anyOrNull(),
        any(),
        anyOrNull(),
        anyOrNull(),
        anyOrNull(),
        any(),
        any(),
        anyOrNull(),
    )

    private suspend fun LightningRepo.restartNodeAny() = restartNode(anyOrNull(), any(), any(), anyOrNull())

    private suspend fun stubWalletExists() {
        whenever(walletRepo.walletExists()).thenReturn(true)
        walletState.value = walletState.value.copy(walletExists = true)
    }

    private fun verifyNodeStarts(count: Int) = verifyBlocking(lightningRepo, times(count)) {
        startAny()
    }

    // Regression #2220: a start still running when the user returns must not swallow that foreground's start
    @Test
    fun `a foreground start asked for during a start that yields to a stop runs after it`() = test {
        stubWalletExists()
        val startEntered = CompletableDeferred<Unit>()
        val finishStart = CompletableDeferred<Unit>()
        whenever(
            lightningRepo.startAny(),
        ).doSuspendableAnswer {
            startEntered.complete(Unit)
            finishStart.await()
            Result.failure(NodeStartYieldedToStopError(null))
        }

        sut.start()
        startEntered.await()
        sut.stop()
        sut.start()
        finishStart.complete(Unit)
        advanceUntilIdle()

        verifyNodeStarts(2)
        assertNull(sut.connectionStartupError.value)
    }

    // A stop deferred before the foreground can stop the node past cancelling, so the foreground's start must run
    @Test
    fun `a foreground start asked for during a start that then succeeds runs after it`() = test {
        stubWalletExists()
        val startEntered = CompletableDeferred<Unit>()
        val finishStart = CompletableDeferred<Unit>()
        whenever(lightningRepo.startAny()).doSuspendableAnswer {
            startEntered.complete(Unit)
            finishStart.await()
            Result.success(Unit)
        }

        sut.start()
        startEntered.await()
        sut.stop()
        sut.start()
        finishStart.complete(Unit)
        advanceUntilIdle()

        verifyNodeStarts(2)
    }

    // The network is up, so nothing else would start the node until the next foreground
    @Test
    fun `a foreground start asked for during a start that fails runs after it`() = test {
        stubWalletExists()
        val startEntered = CompletableDeferred<Unit>()
        val finishStart = CompletableDeferred<Unit>()
        var starts = 0
        whenever(lightningRepo.startAny()).doSuspendableAnswer {
            if (starts++ == 0) {
                startEntered.complete(Unit)
                finishStart.await()
            }
            Result.failure(AppError("Connection failed"))
        }

        sut.start()
        startEntered.await()
        sut.start()
        finishStart.complete(Unit)
        advanceUntilIdle()

        verifyNodeStarts(2)
    }

    @Test
    fun `a start that fails with no foreground start asked for meanwhile runs once`() = test {
        stubWalletExists()
        whenever(lightningRepo.startAny()).thenReturn(Result.failure(AppError("Connection failed")))

        sut.start()
        advanceUntilIdle()

        verifyNodeStarts(1)
    }

    @Test
    fun `a start opens the on-chain wallet offline, where the node waits for the network`() = test {
        stubWalletExists()
        isOnline.value = ConnectivityState.DISCONNECTED
        advanceUntilIdle()

        sut.start()
        advanceUntilIdle()

        verify(onchainStarter).ensureOpen(0)
        verifyNodeStarts(0)
    }

    @Test
    fun `the wallet hears of the server after each replay and after one is saved, before the node starts`() = test {
        stubWalletExists()
        whenever(lightningRepo.startAny()).thenReturn(Result.success(Unit))
        whenever(lightningRepo.validateElectrumServer(any())).thenReturn(Result.success(Unit))
        val settings = stubSettingsUpdate()
        whenever(settingsStore.data).thenReturn(settings)

        sut.start()
        advanceUntilIdle()
        val order = inOrder(onchainStarter, lightningRepo)
        order.verify(onchainStarter).compareServer()
        order.verify(lightningRepo).startAny()
        verifyNodeStarts(1)

        sut.openConnectionRecovery()
        advanceUntilIdle()
        verify(onchainStarter, times(2)).compareServer()

        sut.editRecoveryElectrum("ssl://electrum.example.com:50002")
        sut.saveRecoveryConnection(electrum = true)
        advanceUntilIdle()
        order.verify(lightningRepo).validateElectrumServer(any())
        order.verify(onchainStarter).compareServer()
        verify(onchainStarter, times(3)).compareServer()
    }

    @Test
    fun `the wallet hears of the server when a connection is tried again, before the node starts`() = test {
        whenever(lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull())).thenReturn(Result.success(Unit))
        sut.openConnectionRecovery()
        advanceUntilIdle()
        clearInvocations(onchainStarter)

        sut.retryRecoveryConnection()
        advanceUntilIdle()

        val order = inOrder(onchainStarter, lightningRepo)
        order.verify(onchainStarter).compareServer()
        order.verify(lightningRepo).restartNode(anyOrNull(), any(), any(), anyOrNull())
        verify(onchainStarter).compareServer()
    }

    @Test
    fun `a start that succeeds with no foreground start asked for meanwhile runs once`() = test {
        stubWalletExists()
        whenever(lightningRepo.startAny()).thenReturn(Result.success(Unit))

        sut.start()
        advanceUntilIdle()

        verifyNodeStarts(1)
    }

    // A stop that is not this app leaving the screen, like the keep-alive service ending, has no foreground after it
    @Test
    fun `a start that yields to a stop while the app is on screen runs again`() = test {
        stubWalletExists()
        var starts = 0
        whenever(lightningRepo.startAny()).doSuspendableAnswer {
            if (starts++ == 0) Result.failure(NodeStartYieldedToStopError(null)) else Result.success(Unit)
        }

        sut.start()
        advanceUntilIdle()

        verifyNodeStarts(2)
        assertNull(sut.connectionStartupError.value)
    }

    // Under the keep-alive service the app leaves the screen without a stop request, then the service stops the node
    @Test
    fun `a start that yields to the keep-alive service's stop in the background does not run again`() = test {
        stubWalletExists()
        val startEntered = CompletableDeferred<Unit>()
        val finishStart = CompletableDeferred<Unit>()
        whenever(lightningRepo.startAny()).doSuspendableAnswer {
            startEntered.complete(Unit)
            finishStart.await()
            Result.failure(NodeStartYieldedToStopError(null))
        }

        sut.start()
        startEntered.await()
        App.currentActivity?.onActivityStopped(activity)
        finishStart.complete(Unit)
        advanceUntilIdle()

        verifyNodeStarts(1)
        verify(lightningRepo, never()).stopDebounced()
    }

    // The stop action ends the service, removes the app's tasks and stops the node, in that order or the reverse
    @Test
    fun `a start that runs again after a yield does not start the node once the app left the screen`() = test {
        stubWalletExists()
        whenever(lightningRepo.startAny()).thenReturn(Result.failure(NodeStartYieldedToStopError(null)))
        var prepared = 0
        whenever(migrationService.peekPendingChannelMigration()).thenAnswer {
            if (++prepared == 2) App.currentActivity?.onActivityStopped(activity)
            null
        }

        sut.start()
        advanceUntilIdle()

        assertEquals(2, prepared)
        verifyNodeStarts(1)
    }

    @Test
    fun `a start that runs again after a yield starts the node off screen under the keep-alive service`() = test {
        stubWalletExists()
        nodeServiceFgState.setForegroundServiceRunning(true)
        whenever(lightningRepo.startAny()).thenReturn(Result.failure(NodeStartYieldedToStopError(null)))
        var prepared = 0
        whenever(migrationService.peekPendingChannelMigration()).thenAnswer {
            if (++prepared == 2) App.currentActivity?.onActivityStopped(activity)
            null
        }

        sut.start()
        advanceUntilIdle()

        verifyNodeStarts(2)
    }

    // The keep-alive service can end and stop the node while a start waits for a server change
    @Test
    fun `a start does not start the node off screen once the keep-alive service ended`() = test {
        stubWalletExists()
        nodeServiceFgState.setForegroundServiceRunning(true)
        whenever(lightningRepo.startAny()).thenReturn(Result.success(Unit))
        whenever { lightningRepo.awaitConfigChange() }.doSuspendableAnswer {
            App.currentActivity?.onActivityStopped(activity)
            nodeServiceFgState.setForegroundServiceRunning(false)
        }

        sut.start()
        advanceUntilIdle()

        verifyNodeStarts(0)
        assertNull(sut.connectionStartupError.value)
    }

    @Test
    fun `a start that waited for a server change starts the node off screen under the keep-alive service`() = test {
        stubWalletExists()
        nodeServiceFgState.setForegroundServiceRunning(true)
        whenever(lightningRepo.startAny()).thenReturn(Result.success(Unit))
        whenever { lightningRepo.awaitConfigChange() }.doSuspendableAnswer {
            App.currentActivity?.onActivityStopped(activity)
        }

        sut.start()
        advanceUntilIdle()

        verifyNodeStarts(1)
    }

    @Test
    fun `a network return off screen without the keep-alive service does not start the node`() = test {
        stubWalletExists()
        whenever(lightningRepo.startAny()).thenReturn(Result.failure(AppError("Connection failed")))
        sut.start()
        advanceUntilIdle()
        App.currentActivity?.onActivityStopped(activity)

        isOnline.value = ConnectivityState.DISCONNECTED
        runCurrent()
        isOnline.value = ConnectivityState.CONNECTED
        advanceUntilIdle()

        verifyNodeStarts(1)
    }

    @Test
    fun `a network return off screen under the keep-alive service starts the node`() = test {
        stubWalletExists()
        nodeServiceFgState.setForegroundServiceRunning(true)
        whenever(lightningRepo.startAny()).thenReturn(Result.failure(AppError("Connection failed")))
        sut.start()
        advanceUntilIdle()
        App.currentActivity?.onActivityStopped(activity)

        isOnline.value = ConnectivityState.DISCONNECTED
        runCurrent()
        isOnline.value = ConnectivityState.CONNECTED
        advanceUntilIdle()

        verifyNodeStarts(2)
    }

    @Test
    fun `a start that keeps yielding to stops while the app is on screen runs again once`() = test {
        stubWalletExists()
        whenever(lightningRepo.startAny()).thenReturn(Result.failure(NodeStartYieldedToStopError(null)))

        sut.start()
        advanceUntilIdle()

        verifyNodeStarts(2)
    }

    @Test
    fun `a start that yields to a stop does not run again while the app stays in the background`() = test {
        stubWalletExists()
        val startEntered = CompletableDeferred<Unit>()
        val finishStart = CompletableDeferred<Unit>()
        whenever(lightningRepo.startAny()).doSuspendableAnswer {
            startEntered.complete(Unit)
            finishStart.await()
            Result.failure(NodeStartYieldedToStopError(null))
        }

        sut.start()
        startEntered.await()
        sut.stop()
        finishStart.complete(Unit)
        advanceUntilIdle()
        isOnline.value = ConnectivityState.DISCONNECTED
        runCurrent()
        isOnline.value = ConnectivityState.CONNECTED
        advanceUntilIdle()

        verifyNodeStarts(1)
    }

    // A start that reached the node after the app left the screen would cancel the stop that deferred
    @Test
    fun `a start still preparing when the app leaves the screen does not start the node`() = test {
        stubWalletExists()
        whenever(migrationService.peekPendingChannelMigration()).thenAnswer {
            sut.stop()
            null
        }

        sut.start()
        advanceUntilIdle()

        verifyNodeStarts(0)
        verify(lightningRepo, times(1)).cancelPendingStop()
        assertNull(sut.connectionStartupError.value)

        whenever(migrationService.peekPendingChannelMigration()).thenReturn(null)
        whenever(lightningRepo.startAny()).thenReturn(Result.failure(AppError("Connection failed")))
        sut.start()
        advanceUntilIdle()

        verifyNodeStarts(1)
        // The foreground start cancels the deferred stop itself; the node start must not cancel a later one.
        verifyBlocking(lightningRepo) {
            start(
                any(),
                anyOrNull(),
                any(),
                anyOrNull(),
                anyOrNull(),
                anyOrNull(),
                any(),
                eq(false),
                anyOrNull(),
            )
        }
    }

    @Test
    fun `a start whose later step failed on a running node is not retried when the network returns`() = test {
        stubWalletExists()
        lightningState.value = lightningState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        whenever(
            lightningRepo.startAny(),
        ).thenReturn(Result.failure(AppError("later step failed")))

        sut.start()
        advanceUntilIdle()
        isOnline.value = ConnectivityState.DISCONNECTED
        runCurrent()
        isOnline.value = ConnectivityState.CONNECTED
        advanceUntilIdle()

        verifyNodeStarts(1)
    }

    @Test
    fun `a failed start runs again after a backoff when the network returns`() = test {
        stubWalletExists()
        whenever(
            lightningRepo.startAny(),
        ).thenReturn(Result.failure(AppError("Connection failed")))

        sut.start()
        advanceUntilIdle()
        isOnline.value = ConnectivityState.DISCONNECTED
        runCurrent()
        isOnline.value = ConnectivityState.CONNECTED
        advanceTimeBy(startRetryBackoffMs - 1)
        runCurrent()
        verifyNodeStarts(1)

        advanceTimeBy(1)
        runCurrent()
        verifyNodeStarts(2)

        // The second failure doubles the wait.
        isOnline.value = ConnectivityState.DISCONNECTED
        runCurrent()
        isOnline.value = ConnectivityState.CONNECTED
        advanceTimeBy(startRetryBackoffMs * 2 - 1)
        runCurrent()
        verifyNodeStarts(2)

        advanceTimeBy(1)
        runCurrent()
        verifyNodeStarts(3)
    }

    @Test
    fun `a failed start waits for the next foreground when the network returns in the background`() = test {
        stubWalletExists()
        whenever(
            lightningRepo.startAny(),
        ).thenReturn(Result.failure(AppError("Connection failed")))

        sut.start()
        advanceUntilIdle()
        sut.stop()
        isOnline.value = ConnectivityState.DISCONNECTED
        runCurrent()
        isOnline.value = ConnectivityState.CONNECTED
        advanceUntilIdle()
        verifyNodeStarts(1)

        sut.start()
        advanceUntilIdle()
        verifyNodeStarts(2)
    }

    @Test
    fun `ordinary node startup failure emits one error toast`() = test {
        whenever(walletRepo.walletExists()).thenReturn(true)
        walletState.value = walletState.value.copy(walletExists = true)
        whenever(
            lightningRepo.startAny(),
        ).thenReturn(Result.failure(AppError("node storage unavailable")))

        ToastEventBus.events.test {
            sut.start()
            advanceUntilIdle()
            assertEquals("node storage unavailable", awaitItem().description)
            expectNoEvents()
        }
        assertFalse(shouldPresentWalletRecovery(false, sut.restoreState.value, sut.connectionStartupError.value))
    }

    @Test
    fun `foreground failure remains restricted when required recovery is pending or unreadable`() = test {
        whenever(walletRepo.walletExists()).thenReturn(true)
        walletState.value = walletState.value.copy(walletExists = true)
        whenever(
            lightningRepo.startAny(),
        ).thenReturn(Result.failure(AppError("node unavailable")))
        for (unreadable in listOf(false, true)) {
            whenever(backupRepo.hasPendingWalletRestore()).doSuspendableAnswer {
                if (unreadable) throw AppError("keychain unavailable") else true
            }
            sut.start()
            advanceUntilIdle()
            val failure = checkNotNull(sut.connectionStartupError.value)
            assertFalse(failure.canProceedWithoutRestore)
            assertTrue(shouldPresentWalletRecovery(false, sut.restoreState.value, failure))
        }
    }

    @Test
    fun `foreground failure with a saved correction retains the recovery editor route`() = test {
        stubRecoveryRecord()
        savePendingCorrection()
        sut.closeConnectionRecovery()
        whenever(walletRepo.walletExists()).thenReturn(true)
        walletState.value = walletState.value.copy(walletExists = true)
        whenever(
            lightningRepo.startAny(),
        ).thenReturn(Result.failure(AppError("node unavailable")))

        whenever(lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull()))
            .thenReturn(Result.failure(AppError("node unavailable")))

        sut.start()
        advanceUntilIdle()

        val failure = checkNotNull(sut.connectionStartupError.value)
        assertTrue(failure.canProceedWithoutRestore)
        assertTrue(shouldPresentWalletRecovery(false, sut.restoreState.value, failure))
        assertTrue(recoveryKeychain.loadString(WalletConnectionRecovery.KEY, 0) != null)
    }

    @Test
    fun `unreadable correction during foreground startup keeps recovery reachable`() = test {
        whenever(walletRepo.walletExists()).thenReturn(true)
        walletState.value = walletState.value.copy(walletExists = true)
        whenever(recoveryKeychain.loadString(WalletConnectionRecovery.KEY, 0))
            .thenAnswer { throw AppError("correction unavailable") }

        sut.start()
        advanceUntilIdle()

        assertTrue(shouldPresentWalletRecovery(false, sut.restoreState.value, sut.connectionStartupError.value))
        verify(lightningRepo, never())
            .startAny()
    }

    @Test
    fun `ordinary node retry failure emits one error toast per attempt`() = test {
        whenever(
            lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull())
        ).thenReturn(Result.failure(AppError("node storage unavailable")))

        ToastEventBus.events.test {
            repeat(2) {
                sut.onRestoreRetry()
                advanceUntilIdle()
                assertEquals("node storage unavailable", awaitItem().description)
                expectNoEvents()
            }
        }
    }

    @Test
    fun `node restore retry remains separate from backup recovery`() = test {
        sut.onRestoreRetry()
        advanceUntilIdle()

        assertEquals(RestoreState.Retry(1), sut.restoreState.value)
        verify(lightningRepo).restartNode(anyOrNull(), any(), any(), anyOrNull())
        verify(backupRepo, never()).performFullRestoreFromLatestBackup(any(), anyOrNull())
    }

    @Test
    fun `node retry preserves pending backup recovery and increments retry count`() = test {
        whenever(backupRepo.hasPendingWalletRestore()).thenReturn(true)
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull()))
            .thenReturn(Result.failure(AppError("backup still unavailable")))
        walletState.value = walletState.value.copy(walletExists = true)
        lightningState.value = lightningState.value.copy(
            nodeLifecycleState = NodeLifecycleState.ErrorStarting(AppError("start failed")),
        )
        advanceUntilIdle()
        assertEquals(RestoreState.BackupFailed(1), sut.restoreState.value)

        sut.onRestoreRetry()
        advanceUntilIdle()

        assertEquals(RestoreState.BackupFailed(2), sut.restoreState.value)
        verify(lightningRepo).restartNode(anyOrNull(), any(), any(), anyOrNull())
        verify(backupRepo).performFullRestoreFromLatestBackup(any(), anyOrNull())
    }

    @Test
    fun `onProceedWithoutRestore should exit failed backup restore without stopping running node`() = test {
        val testError = AppError("restore failed")
        whenever(backupRepo.getLatestBackupTime()).thenReturn(1uL)
        whenever(
            backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())
        ).thenReturn(Result.failure(testError))
        lightningState.value = lightningState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        sut.restoreWallet("mnemonic", "passphrase")
        walletState.value = walletState.value.copy(walletExists = true)
        advanceUntilIdle()
        assertEquals(RestoreState.BackupFailed(1, hasPendingWalletRestore = false), sut.restoreState.value)

        sut.onProceedWithoutRestore(onDone = {})
        advanceUntilIdle()

        assertEquals(RestoreState.Settled, sut.restoreState.value)
        verify(lightningRepo, never()).stop()
    }

    @Test
    fun `proceed cannot dismiss pending wallet recovery`() = test {
        whenever(backupRepo.hasPendingWalletRestore()).thenReturn(true)
        walletState.value = walletState.value.copy(walletExists = true)
        lightningState.value = lightningState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        advanceUntilIdle()
        val pendingState = sut.restoreState.value
        var dismissed = false

        repeat(3) {
            sut.onProceedWithoutRestore { dismissed = true }
            advanceUntilIdle()
        }

        assertEquals(pendingState, sut.restoreState.value)
        assertFalse(dismissed)
        verify(lightningRepo, never()).stop()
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
            sut.onBackupRestoreRetry()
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
        whenever(backupRepo.getLatestBackupTime()).thenReturn(1uL)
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
        sut.onBackupRestoreRetry()
        advanceUntilIdle()
        assertEquals(RestoreState.BackupFailed(1, hasPendingWalletRestore = false), sut.restoreState.value)
        sut.onBackupRestoreRetry()
        advanceUntilIdle()
        assertEquals(RestoreState.BackupFailed(2, hasPendingWalletRestore = false), sut.restoreState.value)
        assertEquals(null, sut.connectionStartupError.value)
        verify(pubkyRepo, never()).scheduleInitializationAfterRestore()

        whenever(backupRepo.hasPendingWalletRestore()).thenReturn(true)
        var dismissed = false
        sut.onProceedWithoutRestore { dismissed = true }
        advanceUntilIdle()
        assertFalse(dismissed)
        assertTrue(sut.restoreState.value is RestoreState.BackupFailed)

        whenever(backupRepo.hasPendingWalletRestore()).thenReturn(false)
        sut.onProceedWithoutRestore { dismissed = true }
        advanceUntilIdle()
        assertTrue(dismissed)
        assertEquals(RestoreState.Settled, sut.restoreState.value)
        verify(backupRepo, times(2)).performFullRestoreFromLatestBackup(any(), anyOrNull())
    }

    @Test
    fun `failed safety marker inspection keeps restore failure closed`() = test {
        whenever(
            backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())
        ).thenReturn(Result.failure(AppError("offline")))
        whenever(backupRepo.hasPendingWalletRestore()).doSuspendableAnswer { throw AppError("keychain unavailable") }
        sut.onBackupRestoreRetry()
        advanceUntilIdle()
        assertEquals(RestoreState.BackupFailed(1), sut.restoreState.value)
        var dismissed = false
        sut.onProceedWithoutRestore { dismissed = true }
        advanceUntilIdle()
        assertFalse(dismissed)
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
        sut.onBackupRestoreRetry()
        sut.onBackupRestoreRetry()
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
    fun `newer RN restore still restores USDT recovery and never falls back after a USDT failure`() = test {
        whenever(migrationService.getRNRemoteBackupTimestamp()).thenReturn(2uL)
        whenever(backupRepo.getLatestBackupTime()).thenReturn(1uL)
        whenever(
            backupRepo.restoreUsdtRecoveryAfterLegacyMigration(anyOrNull()),
        ).thenReturn(Result.failure(AppError("VSS offline")))
        whenever(walletRepo.restoreWallet(any(), anyOrNull())).thenReturn(Result.success(Unit))
        sut.restoreWallet("mnemonic", "passphrase")
        walletState.value = walletState.value.copy(walletExists = true)
        advanceUntilIdle()
        assertEquals(RestoreState.BackupFailed(1, hasPendingWalletRestore = false), sut.restoreState.value)
        verify(migrationService).restoreFromRNRemoteBackup()
        verify(backupRepo).restoreUsdtRecoveryAfterLegacyMigration(anyOrNull())
        verify(backupRepo, never()).performFullRestoreFromLatestBackup(any(), anyOrNull())
    }

    @Test
    fun `pending wallet restore retry bypasses newer RN backup`() = test {
        whenever(backupRepo.hasPendingWalletRestore()).thenReturn(true)
        whenever { migrationService.getRNRemoteBackupTimestamp() }.thenReturn(2uL)
        whenever(backupRepo.getLatestBackupTime()).thenReturn(null)
        whenever(
            backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())
        ).thenReturn(Result.success(emptySet()))
        walletState.value = walletState.value.copy(walletExists = true)
        advanceUntilIdle()

        sut.onBackupRestoreRetry()
        advanceUntilIdle()

        assertEquals(RestoreState.Completed(), sut.restoreState.value)
        val ordered = inOrder(migrationService, backupRepo)
        ordered.verify(migrationService).setRestoringFromRNRemoteBackup(false)
        ordered.verify(backupRepo).performFullRestoreFromLatestBackup(any(), anyOrNull())
        verify(migrationService, never()).restoreFromRNRemoteBackup()
    }

    @Test
    fun `cancelled wallet restore retry clears transient backup gate`() = test {
        whenever(backupRepo.hasPendingWalletRestore()).thenReturn(true)
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull()))
            .thenReturn(Result.failure(CancellationException("cancelled")))
        walletState.value = walletState.value.copy(walletExists = true)
        advanceUntilIdle()

        val job = sut.onBackupRestoreRetry()
        job.join()

        assertTrue(job.isCancelled)
        verify(backupRepo).setRestorePending(true)
        verify(backupRepo).setRestorePending(false)
    }

    @Test
    fun `restore state should transition as expected`() = test {
        whenever(backupRepo.getLatestBackupTime()).thenReturn(1uL)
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
        whenever(backupRepo.getLatestBackupTime()).thenReturn(1uL)
        whenever(
            backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())
        ).thenReturn(Result.success(emptySet()))

        sut.restoreWallet("mnemonic", "passphrase")

        // The node starts and syncs from here, so the gate must already be closed.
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
    fun `an import that a wipe ends leaves no migration screen`() = test {
        whenever(migrationService.isMigrationChecked()).thenReturn(false)
        whenever(migrationService.hasRNWalletData()).thenReturn(true)
        whenever(migrationService.migrateFromReactNative()).doSuspendableAnswer { awaitCancellation() }
        val importing = createViewModel()
        advanceUntilIdle()
        assertTrue(importing.isCheckingRNMigration.value)
        verify(migrationService, never()).setShowingMigrationLoading(false)

        connectionRecovery.takeOverIdentity(30.seconds) { }

        verify(migrationService).setShowingMigrationLoading(false)
        verify(migrationService, never()).markMigrationChecked()
    }

    @Test
    fun `a restore that a wipe ends holds nothing back afterwards`() = test {
        val settingsData = stubSettingsUpdate()
        whenever(walletRepo.restoreWallet(any(), anyOrNull())).doSuspendableAnswer {
            throw CancellationException("Wallet wipe started")
        }

        launch { sut.restoreWallet("mnemonic", "passphrase") }.join()

        verify(backupRepo).setRestorePending(true)
        verify(backupRepo).setRestorePending(false)
        assertEquals(0L, settingsData.value.pendingRestoreActivitySeenSince)
        assertFalse(sut.isSettingUpWallet.value)
    }

    @Test
    fun `backup restore should reinitialize pubky state after metadata restore`() = test {
        whenever(backupRepo.getLatestBackupTime()).thenReturn(1uL)
        whenever(
            backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())
        ).thenReturn(Result.success(emptySet()))

        sut.restoreWallet("mnemonic", "passphrase")
        walletState.value = walletState.value.copy(walletExists = true)
        advanceUntilIdle()

        verify(pubkyRepo).scheduleInitializationAfterRestore()
    }

    @Test
    fun `start should call refreshBip21 when restore state is idle`() = test {
        // Create fresh mocks for this test
        val testWalletRepo: WalletRepo = mock()
        val testLightningRepo: LightningRepo = mock()

        // Create a wallet state with walletExists = true
        val testWalletState = MutableStateFlow(WalletState(walletExists = true))

        // Set up mocks BEFORE creating SUT
        whenever(testWalletRepo.walletState).thenReturn(testWalletState)
        whenever(testWalletRepo.balanceState).thenReturn(balanceState)
        whenever(testWalletRepo.walletExists()).thenReturn(true)
        whenever(testLightningRepo.lightningState).thenReturn(lightningState)
        whenever(testLightningRepo.isRecoveryMode).thenReturn(isRecoveryMode)
        whenever(
            testLightningRepo.start(
                any(),
                anyOrNull(),
                any(),
                anyOrNull(),
                anyOrNull(),
                anyOrNull(),
                any(),
                any(),
                anyOrNull(),
            ),
        ).thenReturn(Result.success(Unit))

        val testSut = WalletViewModel(
            context = context,
            bgDispatcher = testDispatcher,
            walletRepo = testWalletRepo,
            lightningRepo = testLightningRepo,
            settingsStore = settingsStore,
            backupRepo = backupRepo,
            blocktankRepo = blocktankRepo,
            pubkyRepo = pubkyRepo,
            migrationService = migrationService,
            connectivityRepo = connectivityRepo,
            connectionRecovery = connectionRecovery,
            wipeCoordinator = wipeCoordinator,
            pubkySwapsRouteRepo = pubkySwapsRouteRepo,
            nodeServiceFgState = nodeServiceFgState,
            sparkRepo = sparkRepo,
            onchainStarter = onchainStarter,
        )

        assertEquals(RestoreState.Initial, testSut.restoreState.value)
        assertEquals(true, testSut.walletExists)

        testSut.start()
        advanceUntilIdle()

        verify(testLightningRepo).start(
            any(),
            anyOrNull(),
            any(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            any(),
            any(),
            anyOrNull(),
        )
        verify(testWalletRepo).refreshBip21()
    }

    // Regression: a start that short-circuits on the isStarting guard never reaches
    // LightningRepo.start, so it must cancel a deferred stop itself or the node stops while foregrounded
    @Test
    fun `foreground start cancels deferred stop while startup is active`() = test {
        val testWalletRepo: WalletRepo = mock()
        val testLightningRepo: LightningRepo = mock()
        val testWalletState = MutableStateFlow(WalletState(walletExists = true))

        whenever(testWalletRepo.walletState).thenReturn(testWalletState)
        whenever(testWalletRepo.balanceState).thenReturn(balanceState)
        whenever(testWalletRepo.walletExists()).thenReturn(true)
        whenever(testLightningRepo.lightningState).thenReturn(lightningState)
        whenever(testLightningRepo.isRecoveryMode).thenReturn(isRecoveryMode)

        val startEntered = CompletableDeferred<Unit>()
        val finishStart = CompletableDeferred<Unit>()
        whenever(
            testLightningRepo.start(
                any(),
                anyOrNull(),
                any(),
                anyOrNull(),
                anyOrNull(),
                anyOrNull(),
                any(),
                any(),
                anyOrNull(),
            ),
        ).doSuspendableAnswer {
            startEntered.complete(Unit)
            finishStart.await()
            Result.success(Unit)
        }

        val testSut = WalletViewModel(
            context = context,
            bgDispatcher = testDispatcher,
            walletRepo = testWalletRepo,
            lightningRepo = testLightningRepo,
            settingsStore = settingsStore,
            backupRepo = backupRepo,
            blocktankRepo = blocktankRepo,
            pubkyRepo = pubkyRepo,
            migrationService = migrationService,
            connectivityRepo = connectivityRepo,
            connectionRecovery = connectionRecovery,
            wipeCoordinator = wipeCoordinator,
            pubkySwapsRouteRepo = pubkySwapsRouteRepo,
            nodeServiceFgState = nodeServiceFgState,
            sparkRepo = sparkRepo,
            onchainStarter = onchainStarter,
        )

        testSut.start()
        startEntered.await()
        testSut.stop()
        testSut.start()

        verify(testLightningRepo).stopDebounced()
        verify(testLightningRepo, times(2)).cancelPendingStop()

        finishStart.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `start should skip refreshBip21 when restore is in progress`() = test {
        // Create fresh mocks for this test
        val testWalletRepo: WalletRepo = mock()
        val testLightningRepo: LightningRepo = mock()

        // Create wallet state with walletExists = true so start() doesn't return early
        val testWalletState = MutableStateFlow(WalletState(walletExists = true))

        // Set up mocks BEFORE creating SUT
        whenever(testWalletRepo.walletState).thenReturn(testWalletState)
        whenever(testWalletRepo.balanceState).thenReturn(balanceState)
        whenever(testWalletRepo.walletExists()).thenReturn(true)
        whenever(testWalletRepo.restoreWallet(any(), anyOrNull())).thenReturn(Result.success(Unit))
        whenever(testLightningRepo.lightningState).thenReturn(lightningState)
        whenever(testLightningRepo.isRecoveryMode).thenReturn(isRecoveryMode)
        whenever(
            testLightningRepo.start(
                any(),
                anyOrNull(),
                any(),
                anyOrNull(),
                anyOrNull(),
                anyOrNull(),
                any(),
                any(),
                anyOrNull(),
            ),
        ).thenReturn(Result.success(Unit))

        val testSut = WalletViewModel(
            context = context,
            bgDispatcher = testDispatcher,
            walletRepo = testWalletRepo,
            lightningRepo = testLightningRepo,
            settingsStore = settingsStore,
            backupRepo = backupRepo,
            blocktankRepo = blocktankRepo,
            pubkyRepo = pubkyRepo,
            migrationService = migrationService,
            connectivityRepo = connectivityRepo,
            connectionRecovery = connectionRecovery,
            wipeCoordinator = wipeCoordinator,
            pubkySwapsRouteRepo = pubkySwapsRouteRepo,
            nodeServiceFgState = nodeServiceFgState,
            sparkRepo = sparkRepo,
            onchainStarter = onchainStarter,
        )

        // Trigger restore to put state in non-idle
        testSut.restoreWallet("mnemonic", null)
        assertEquals(RestoreState.InProgress.Wallet, testSut.restoreState.value)

        testSut.start()
        advanceUntilIdle()

        verify(testWalletRepo, never()).refreshBip21()
    }

    @Test
    fun `start waits out an rn remote restore instead of opening the node`() = test {
        val testWalletRepo: WalletRepo = mock()
        val testLightningRepo: LightningRepo = mock()
        val testWalletState = MutableStateFlow(WalletState(walletExists = true))

        whenever(migrationService.isRestoringFromRNRemoteBackup).thenReturn(MutableStateFlow(true))
        whenever(testWalletRepo.walletState).thenReturn(testWalletState)
        whenever(testWalletRepo.balanceState).thenReturn(balanceState)
        whenever(testWalletRepo.walletExists()).thenReturn(true)
        whenever(testWalletRepo.restoreWallet(any(), anyOrNull())).thenReturn(Result.success(Unit))
        whenever(testLightningRepo.lightningState).thenReturn(lightningState)
        whenever(testLightningRepo.isRecoveryMode).thenReturn(isRecoveryMode)
        stubSuccessfulNodeStart(testLightningRepo)

        val testSut = WalletViewModel(
            context = context,
            bgDispatcher = testDispatcher,
            walletRepo = testWalletRepo,
            lightningRepo = testLightningRepo,
            settingsStore = settingsStore,
            backupRepo = backupRepo,
            blocktankRepo = blocktankRepo,
            pubkyRepo = pubkyRepo,
            migrationService = migrationService,
            connectivityRepo = connectivityRepo,
            connectionRecovery = connectionRecovery,
            wipeCoordinator = wipeCoordinator,
            pubkySwapsRouteRepo = pubkySwapsRouteRepo,
            nodeServiceFgState = nodeServiceFgState,
            sparkRepo = sparkRepo,
            onchainStarter = onchainStarter,
        )

        testSut.restoreWallet("mnemonic", null)
        testSut.start()
        advanceTimeBy(31.seconds)

        verifyNodeNotStarted(testLightningRepo)

        testSut.onRestoreContinue()
        advanceUntilIdle()

        verifyNodeStarted(testLightningRepo)
    }

    @Test
    fun `restore retry rebuilds the node with the pending channel file`() = test {
        val pending = PendingChannelMigration(channelManager = byteArrayOf(1), channelMonitors = listOf(byteArrayOf(2)))
        whenever(migrationService.peekPendingChannelMigration()).thenReturn(pending)
        whenever(lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull())).thenReturn(Result.success(Unit))

        sut.onRestoreRetry()
        advanceUntilIdle()

        verifyNodeNotStarted(lightningRepo)
        val migration = argumentCaptor<ChannelDataMigration>()
        verify(lightningRepo).restartNode(migration.capture(), eq(0), eq(false), anyOrNull())
        assertEquals(listOf(1.toUByte()), migration.firstValue.channelManager)
        assertEquals(listOf(listOf(2.toUByte())), migration.firstValue.channelMonitors)
        inOrder(migrationService) {
            verify(migrationService).lockChannelMigration()
            verify(migrationService).peekPendingChannelMigration()
            verify(migrationService).consumePendingChannelMigration()
            verify(migrationService).unlockChannelMigration()
        }
    }

    @Test
    fun `restore retry keeps pending channels when restart fails`() = test {
        val pending = PendingChannelMigration(channelManager = byteArrayOf(1), channelMonitors = listOf(byteArrayOf(2)))
        whenever(migrationService.peekPendingChannelMigration()).thenReturn(pending)
        whenever(lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull()))
            .thenReturn(Result.failure(AppError("restart failed")))

        sut.onRestoreRetry()
        advanceUntilIdle()

        verifyNodeNotStarted(lightningRepo)
        verify(lightningRepo).restartNode(anyOrNull(), any(), any(), anyOrNull())
        verify(migrationService, never()).consumePendingChannelMigration()
        verify(migrationService).unlockChannelMigration()
    }

    @Test
    fun `restore retry keeps pending channels when restart yields to background stop`() = test {
        val pending = PendingChannelMigration(channelManager = byteArrayOf(1), channelMonitors = listOf(byteArrayOf(2)))
        whenever(migrationService.peekPendingChannelMigration()).thenReturn(pending)
        whenever(lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull())).thenReturn(
            Result.failure(NodeStartYieldedToStopError(AppError("start failed"))),
        )

        sut.onRestoreRetry()
        advanceUntilIdle()

        verifyNodeNotStarted(lightningRepo)
        verify(lightningRepo).restartNode(anyOrNull(), any(), any(), anyOrNull())
        verify(migrationService, never()).consumePendingChannelMigration()
        verify(migrationService).unlockChannelMigration()
    }

    @Test
    fun `rn local migration start holds the channel migration lock until consumption`() = test {
        advanceUntilIdle()
        val pending = PendingChannelMigration(channelManager = byteArrayOf(1), channelMonitors = listOf(byteArrayOf(2)))
        whenever(migrationService.isMigrationChecked()).thenReturn(false)
        whenever(migrationService.hasRNWalletData()).thenReturn(true)
        whenever(migrationService.peekPendingChannelMigration()).thenReturn(pending)
        whenever(walletRepo.walletExists()).thenReturn(true)
        stubSuccessfulNodeStart(lightningRepo)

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
            nodeServiceFgState = nodeServiceFgState,
            sparkRepo = sparkRepo,
            onchainStarter = onchainStarter,
        )
        advanceUntilIdle()

        // The migration's own start; the one after it on screen is skipped by the repo for a running node.
        verifyBlocking(lightningRepo, atLeastOnce()) { startAny() }
        inOrder(migrationService) {
            verify(migrationService).lockChannelMigration()
            verify(migrationService).peekPendingChannelMigration()
            verify(migrationService).consumePendingChannelMigration()
            verify(migrationService).unlockChannelMigration()
        }
    }

    private suspend fun stubRnMigration() {
        whenever(migrationService.isMigrationChecked()).thenReturn(false)
        whenever(migrationService.hasRNWalletData()).thenReturn(true)
        stubWalletExists()
        stubSuccessfulNodeStart(lightningRepo)
    }

    private fun migratingViewModel() = WalletViewModel(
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
        nodeServiceFgState = nodeServiceFgState,
        sparkRepo = sparkRepo,
        onchainStarter = onchainStarter,
    )

    // The migration loader hides the wallet screen, so that screen's foreground cannot start the node
    @Test
    fun `rn local migration start left off screen runs on the loader's next foreground`() = test {
        stubRnMigration()
        App.currentActivity?.onActivityStopped(activity)

        val viewModel = migratingViewModel()
        advanceUntilIdle()
        verifyNodeNotStarted(lightningRepo)

        App.currentActivity?.onActivityStarted(activity)
        viewModel.startAfterMigration()
        advanceUntilIdle()

        verifyNodeStarts(1)
    }

    @Test
    fun `rn local migration start left off screen twice runs on the loader's foreground after`() = test {
        stubRnMigration()
        App.currentActivity?.onActivityStopped(activity)
        val viewModel = migratingViewModel()
        advanceUntilIdle()
        var prepared = 0
        whenever(migrationService.peekPendingChannelMigration()).thenAnswer {
            if (++prepared == 1) App.currentActivity?.onActivityStopped(activity)
            null
        }

        App.currentActivity?.onActivityStarted(activity)
        viewModel.startAfterMigration()
        advanceUntilIdle()
        verifyNodeNotStarted(lightningRepo)

        App.currentActivity?.onActivityStarted(activity)
        viewModel.startAfterMigration()
        advanceUntilIdle()

        verifyNodeStarts(1)
    }

    @Test
    fun `the loader's foreground starts nothing while the rn local migration runs`() = test {
        stubRnMigration()
        val finishMigration = CompletableDeferred<Unit>()
        whenever { migrationService.migrateFromReactNative() }.doSuspendableAnswer { finishMigration.await() }

        val viewModel = migratingViewModel()
        advanceUntilIdle()
        viewModel.startAfterMigration()
        advanceUntilIdle()

        verifyNodeNotStarted(lightningRepo)
        verify(lightningRepo, never()).cancelPendingStop()

        finishMigration.complete(Unit)
        advanceUntilIdle()

        // The migration's own start, then the one after it on screen, which the repo skips for a running node.
        verifyNodeStarts(2)
    }

    // The loader hides the wallet screen, so the loader's own background requests the stop
    @Test
    fun `rn local migration start yields to the loader's background stop and runs on its next foreground`() = test {
        stubRnMigration()
        val finishMigration = CompletableDeferred<Unit>()
        whenever { migrationService.migrateFromReactNative() }.doSuspendableAnswer { finishMigration.await() }
        val viewModel = migratingViewModel()
        var prepared = 0
        whenever(migrationService.peekPendingChannelMigration()).thenAnswer {
            if (++prepared == 1) {
                App.currentActivity?.onActivityStopped(activity)
                viewModel.stop()
            }
            null
        }

        finishMigration.complete(Unit)
        advanceUntilIdle()

        verifyNodeNotStarted(lightningRepo)
        verify(lightningRepo).stopDebounced()

        App.currentActivity?.onActivityStarted(activity)
        viewModel.startAfterMigration()
        advanceUntilIdle()

        verifyNodeStarts(1)
    }

    // The stop the loader's background deferred would otherwise fire on screen and stop the running node
    @Test
    fun `the loader's foreground cancels its background stop when the node is running`() = test {
        stubRnMigration()
        val viewModel = migratingViewModel()
        advanceUntilIdle()
        lightningState.value = lightningState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)

        viewModel.stop()
        viewModel.startAfterMigration()
        advanceUntilIdle()

        inOrder(lightningRepo) {
            verify(lightningRepo).stopDebounced()
            verify(lightningRepo).cancelPendingStop()
        }
        verify(lightningRepo, never()).stop()
    }

    // That foreground comes before the migration's start ends, so it cannot cancel the stop itself
    @Test
    fun `rn local migration start that succeeds cancels a loader stop requested while it ran`() = test {
        stubRnMigration()
        val finishMigration = CompletableDeferred<Unit>()
        whenever { migrationService.migrateFromReactNative() }.doSuspendableAnswer { finishMigration.await() }
        val viewModel = migratingViewModel()
        var starts = 0
        whenever(lightningRepo.startAny()).doSuspendableAnswer {
            // Only the migration's own start: a later one would ask for the next and never end.
            if (starts++ == 0) {
                viewModel.stop()
                viewModel.startAfterMigration()
            }
            lightningState.value = lightningState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
            Result.success(Unit)
        }

        finishMigration.complete(Unit)
        advanceUntilIdle()

        inOrder(lightningRepo) {
            verify(lightningRepo).stopDebounced()
            verify(lightningRepo).cancelPendingStop()
        }
        verify(lightningRepo, never()).stop()
    }

    // The loader's foreground can come before the migration's start ends, and no other follows it
    @Test
    fun `rn local migration start that yields as the app returns to the screen runs again`() = test {
        stubRnMigration()
        App.currentActivity?.onActivityStopped(activity)
        var unlocks = 0
        whenever(migrationService.unlockChannelMigration()).thenAnswer {
            if (unlocks++ == 0) App.currentActivity?.onActivityStarted(activity)
            Unit
        }

        migratingViewModel()
        advanceUntilIdle()

        verifyNodeStarts(1)
    }

    private suspend fun stubSuccessfulNodeStart(repo: LightningRepo) {
        whenever(
            repo.start(
                any(),
                anyOrNull(),
                any(),
                anyOrNull(),
                anyOrNull(),
                anyOrNull(),
                any(),
                any(),
                anyOrNull(),
            ),
        ).thenReturn(Result.success(Unit))
    }

    private suspend fun verifyNodeNotStarted(repo: LightningRepo) {
        verify(
            repo,
            never(),
        ).start(
            any(),
            anyOrNull(),
            any(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            any(),
            any(),
            anyOrNull(),
        )
    }

    private suspend fun verifyNodeStarted(repo: LightningRepo) {
        verify(repo).start(
            any(),
            anyOrNull(),
            any(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            any(),
            any(),
            anyOrNull(),
        )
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
        whenever(lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull())).thenReturn(Result.success(Unit))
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
        verify(
            lightningRepo,
            never()
        ).startAny()
    }

    @Test
    fun `saving Electrum does not require broken RGS or discard its unsaved draft`() = test {
        val stored = MutableStateFlow(
            SettingsData(electrumServer = "ssl://old.example:50002", rgsServerUrl = "https://old-rgs.example")
        )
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
        sut.openConnectionRecovery()
        advanceUntilIdle()
        sut.editRecoveryElectrum("ssl://chosen.example:50002")
        sut.editRecoveryRgs("https://draft-rgs.example")
        sut.saveRecoveryConnection(electrum = true)
        advanceUntilIdle()
        assertTrue(checkNotNull(sut.connectionEditor.value).saved)
        assertEquals("ssl://chosen.example:50002", stored.value.electrumServer)
        assertEquals("https://old-rgs.example", stored.value.rgsServerUrl)
        assertEquals("https://draft-rgs.example", sut.connectionEditor.value?.rgs)
        verify(lightningRepo, never()).validateRgsUrl(any())
        verify(lightningRepo, never()).restartNode(anyOrNull(), any(), any(), anyOrNull())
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
        whenever(lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull())).thenReturn(Result.success(Unit))
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull()))
            .thenReturn(Result.success(emptySet()))
        lightningState.value = lightningState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        sut.openConnectionRecovery()
        advanceUntilIdle()
        sut.editRecoveryElectrum("ssl://corrected.example:50002")
        sut.saveRecoveryConnection(electrum = true)
        advanceUntilIdle()
        sut.closeConnectionRecovery()
        sut.onBackupRestoreRetry()
        advanceUntilIdle()
        verify(lightningRepo).restartNode(anyOrNull(), eq(0), any(), anyOrNull())
        verify(backupRepo).performFullRestoreFromLatestBackup(any(), anyOrNull())
        assertEquals(RestoreState.Completed(), sut.restoreState.value)
    }

    @Test
    fun `connection recovery cancellation preserves wallet state observation`() = test {
        val restoring = CompletableDeferred<Unit>()
        whenever(backupRepo.getLatestBackupTime()).thenReturn(1uL)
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
        whenever(backupRepo.getLatestBackupTime()).thenReturn(1uL)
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
        assertTrue(shouldFinishWalletInitialization(NodeLifecycleState.Running, sut.restoreState.value, false))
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
    fun `saved correction restarts a running node once while required restore stays pending`() = test {
        stubRecoveryRecord()
        whenever(recoveryKeychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
        whenever(backupRepo.hasPendingWalletRestore()).thenReturn(true)
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull()))
            .thenReturn(Result.failure(AppError("vss down")))
        whenever(lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull())).thenReturn(Result.success(Unit))
        whenever(
            lightningRepo.startAny(),
        ).thenReturn(Result.success(Unit))
        whenever(walletRepo.walletExists()).thenReturn(true)
        walletState.value = walletState.value.copy(walletExists = true)
        lightningState.value = lightningState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        advanceUntilIdle()
        sut.openConnectionRecovery()
        advanceUntilIdle()
        sut.editRecoveryElectrum("ssl://corrected.example:50002")
        sut.saveRecoveryConnection(electrum = true)
        advanceUntilIdle()
        sut.closeConnectionRecovery()
        sut.onBackupRestoreRetry()
        advanceUntilIdle()
        verify(lightningRepo, times(1)).restartNode(anyOrNull(), any(), any(), anyOrNull())

        repeat(3) {
            sut.start()
            advanceUntilIdle()
            sut.onBackupRestoreRetry()
            advanceUntilIdle()
        }

        verify(lightningRepo, times(1)).restartNode(anyOrNull(), any(), any(), anyOrNull())
    }

    @Test
    fun `wallet removal clears startup failure before the next wallet restore`() = test {
        whenever(lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull()))
            .thenReturn(Result.failure(AppError("storage unavailable")))
        walletState.value = walletState.value.copy(walletExists = true)
        sut.onRestoreRetry()
        advanceUntilIdle()
        assertTrue(sut.connectionStartupError.value != null)
        walletState.value = walletState.value.copy(walletExists = false)
        runCurrent()

        val releaseRestore = CompletableDeferred<Unit>()
        whenever(walletRepo.restoreWallet(any(), anyOrNull())).thenReturn(Result.success(Unit))
        whenever(backupRepo.getLatestBackupTime()).thenReturn(1uL)
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())).doSuspendableAnswer {
            releaseRestore.await()
            Result.success(emptySet())
        }
        sut.restoreWallet("mnemonic", null)
        walletState.value = walletState.value.copy(walletExists = true)
        runCurrent()

        assertEquals(null, sut.connectionStartupError.value)
        releaseRestore.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `backup only retry with saved correction counts one retry`() = test {
        stubRecoveryRecord()
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull()))
            .thenReturn(Result.failure(AppError("restore completion unavailable")))
        whenever(lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull())).thenReturn(Result.success(Unit))
        lightningState.value = lightningState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        sut.onBackupRestoreRetry()
        advanceUntilIdle()
        assertEquals(RestoreState.BackupFailed(1, hasPendingWalletRestore = false), sut.restoreState.value)
        sut.openConnectionRecovery()
        advanceUntilIdle()
        sut.editRecoveryElectrum("ssl://corrected.example:50002")
        sut.saveRecoveryConnection(electrum = true)
        advanceUntilIdle()
        sut.closeConnectionRecovery()

        sut.onBackupRestoreRetry()
        advanceUntilIdle()

        assertEquals(RestoreState.BackupFailed(2, hasPendingWalletRestore = false), sut.restoreState.value)
    }

    private suspend fun TestScope.savePendingCorrection(url: String = "ssl://corrected.example:50002") {
        sut.openConnectionRecovery()
        advanceUntilIdle()
        sut.editRecoveryElectrum(url)
        sut.saveRecoveryConnection(electrum = true)
        advanceUntilIdle()
        sut.closeConnectionRecovery()
    }

    private suspend fun TestScope.preparePendingCorrection() {
        stubRecoveryRecord()
        whenever(recoveryKeychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
        whenever(backupRepo.hasPendingWalletRestore()).thenReturn(true)
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull()))
            .thenReturn(Result.failure(AppError("vss down")))
        whenever(lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull())).thenReturn(Result.success(Unit))
        walletState.value = walletState.value.copy(walletExists = true)
        lightningState.value = lightningState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        advanceUntilIdle()
        savePendingCorrection()
    }

    @Test
    fun `connection retry keeps recovery visible while required download is pending`() = test {
        preparePendingCorrection()
        val finishRestore = CompletableDeferred<Unit>()
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())).doSuspendableAnswer {
            finishRestore.await()
            Result.success(emptySet())
        }

        sut.onRestoreRetry()
        runCurrent()
        try {
            assertEquals(NodeLifecycleState.Running, lightningState.value.nodeLifecycleState)
            assertEquals(null, sut.connectionStartupError.value)
            assertEquals(RestoreState.InProgress.Metadata, sut.restoreState.value)
            assertTrue(shouldPresentWalletRecovery(false, sut.restoreState.value, sut.connectionStartupError.value))
            assertFalse(shouldFinishWalletInitialization(NodeLifecycleState.Running, sut.restoreState.value, false))
        } finally {
            finishRestore.complete(Unit)
        }
        advanceUntilIdle()
        assertEquals(RestoreState.Completed(), sut.restoreState.value)
        assertFalse(shouldPresentWalletRecovery(false, sut.restoreState.value, sut.connectionStartupError.value))
    }

    @Test
    fun `cold retry retains recovery while initial marker observation is delayed`() = test {
        runCurrent()
        val finishObservation = CompletableDeferred<Unit>()
        val finishRestart = CompletableDeferred<Unit>()
        var markerReads = 0
        whenever(backupRepo.hasPendingWalletRestore()).doSuspendableAnswer {
            if (markerReads++ == 0) finishObservation.await()
            true
        }
        whenever(walletRepo.walletExists()).thenReturn(true)
        whenever(
            lightningRepo.startAny(),
        ).thenReturn(Result.failure(AppError("node unavailable")))
        whenever(lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull())).doSuspendableAnswer {
            finishRestart.await()
            Result.success(Unit)
        }
        whenever(
            backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull())
        ).thenReturn(Result.success(emptySet()))
        walletState.value = walletState.value.copy(walletExists = true)
        runCurrent()
        try {
            sut.start()
            runCurrent()
            assertEquals(RestoreState.Initial, sut.restoreState.value)
            assertTrue(checkNotNull(sut.connectionStartupError.value).requiresRecovery)

            sut.onRestoreRetry()
            runCurrent()

            verify(lightningRepo).restartNode(anyOrNull(), any(), any(), anyOrNull())
            assertEquals(RestoreState.Initial, sut.restoreState.value)
            assertTrue(shouldPresentWalletRecovery(false, sut.restoreState.value, sut.connectionStartupError.value))
        } finally {
            finishObservation.complete(Unit)
            finishRestart.complete(Unit)
        }
        advanceUntilIdle()
        assertEquals(RestoreState.Completed(), sut.restoreState.value)
        assertNull(sut.connectionStartupError.value)
        assertFalse(shouldPresentWalletRecovery(false, sut.restoreState.value, sut.connectionStartupError.value))
    }

    @Test
    fun `new correction rebuilds the node again while required restore remains pending`() = test {
        preparePendingCorrection()
        sut.onBackupRestoreRetry()
        advanceUntilIdle()
        savePendingCorrection("ssl://new-correction.example:50002")
        sut.onBackupRestoreRetry()
        advanceUntilIdle()
        sut.onBackupRestoreRetry()
        advanceUntilIdle()
        verify(lightningRepo, times(2)).restartNode(anyOrNull(), any(), any(), anyOrNull())
    }

    @Test
    fun `same seed replacement cannot reuse an earlier lifecycle connection acknowledgement`() = test {
        preparePendingCorrection()
        sut.onBackupRestoreRetry()
        advanceUntilIdle()
        connectionRecovery.withIdentityChange { }
        sut.onBackupRestoreRetry()
        advanceUntilIdle()
        verify(lightningRepo, times(2)).restartNode(anyOrNull(), any(), any(), anyOrNull())
    }

    @Test
    fun `failed node restart does not acknowledge the saved correction`() = test {
        preparePendingCorrection()
        whenever(lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull())).thenReturn(
            Result.failure(AppError("node failed")),
            Result.success(Unit),
        )
        sut.onBackupRestoreRetry()
        advanceUntilIdle()
        sut.onBackupRestoreRetry()
        advanceUntilIdle()
        sut.onBackupRestoreRetry()
        advanceUntilIdle()
        verify(lightningRepo, times(2)).restartNode(anyOrNull(), any(), any(), anyOrNull())
    }

    @Test
    fun `local followup failure does not forget the successful node configuration`() = test {
        preparePendingCorrection()
        whenever(walletRepo.syncBalances()).doSuspendableAnswer { throw AppError("balance unavailable") }
        sut.onBackupRestoreRetry()
        advanceUntilIdle()
        sut.onBackupRestoreRetry()
        advanceUntilIdle()
        verify(lightningRepo, times(1)).restartNode(anyOrNull(), any(), any(), anyOrNull())
    }

    @Test
    fun `restore completion failure cannot replay a completed correction over later settings`() = test {
        val stored = stubRecoveryRecord()
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull()))
            .thenReturn(Result.failure(AppError("restore completion unavailable")))
        whenever(lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull())).thenReturn(Result.success(Unit))
        whenever(
            lightningRepo.startAny(),
        ).thenReturn(Result.success(Unit))
        whenever(walletRepo.walletExists()).thenReturn(true)
        walletState.value = walletState.value.copy(walletExists = true)
        lightningState.value = lightningState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        advanceUntilIdle()
        savePendingCorrection()
        repeat(2) {
            sut.onBackupRestoreRetry()
            advanceUntilIdle()
        }
        var proceeded = false
        sut.onProceedWithoutRestore { proceeded = true }
        advanceUntilIdle()
        assertTrue(proceeded)
        settingsStore.update { it.copy(electrumServer = "ssl://later-settings.example:50002") }
        sut.start()
        advanceUntilIdle()
        assertEquals("ssl://later-settings.example:50002", stored.value.electrumServer)
    }

    @Test
    fun `proceed retains an unapplied correction until explicit retry`() = test {
        stubRecoveryRecord()
        whenever(backupRepo.performFullRestoreFromLatestBackup(any(), anyOrNull()))
            .thenReturn(Result.failure(AppError("restore completion unavailable")))
        lightningState.value = lightningState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        repeat(2) {
            sut.onBackupRestoreRetry()
            advanceUntilIdle()
        }
        savePendingCorrection()
        var proceeded = false
        sut.onProceedWithoutRestore { proceeded = true }
        advanceUntilIdle()
        assertFalse(proceeded)
        assertTrue(recoveryKeychain.loadString(WalletConnectionRecovery.KEY, 0) != null)
        verify(recoveryKeychain, never()).delete(WalletConnectionRecovery.KEY, 0)
        assertFalse(checkNotNull(sut.connectionStartupError.value).canProceedWithoutRestore)
        whenever(lightningRepo.restartNode(anyOrNull(), any(), any(), anyOrNull())).thenReturn(Result.success(Unit))
        sut.onBackupRestoreRetry()
        advanceUntilIdle()
        sut.onProceedWithoutRestore { proceeded = true }
        advanceUntilIdle()
        assertTrue(proceeded)
        assertEquals(null, recoveryKeychain.loadString(WalletConnectionRecovery.KEY, 0))
    }
}
