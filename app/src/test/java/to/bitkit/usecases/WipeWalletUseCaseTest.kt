package to.bitkit.usecases

import com.google.android.gms.tasks.Task
import com.google.firebase.installations.FirebaseInstallations
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.AppDb
import to.bitkit.data.CacheStore
import to.bitkit.data.SettingsStore
import to.bitkit.data.WidgetsStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.models.NodeLifecycleState
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.BlocktankRepo
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.PaykitUsdtPaymentRepo
import to.bitkit.repositories.PrivatePaykitAddressReservationRepo
import to.bitkit.repositories.PrivatePaykitRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySwapsRouteRepo
import to.bitkit.repositories.UsdtRepo
import to.bitkit.repositories.WakeRepo
import to.bitkit.repositories.WatchLinkRepo
import to.bitkit.repositories.WatchOnlyAccountRepo
import to.bitkit.services.CoreService
import to.bitkit.services.MigrationService
import to.bitkit.services.PaykitSdkService
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.connectionRecoveryFixture
import javax.inject.Provider
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class WipeWalletUseCaseTest : BaseUnitTest() {

    private val backupRepo = mock<BackupRepo>()
    private val keychain = mock<Keychain>()
    private val coreService = mock<CoreService>()
    private val usdtRepo = mock<UsdtRepo>()
    private val paykitUsdtPaymentRepo = mock<PaykitUsdtPaymentRepo>()
    private val db = mock<AppDb>()
    private val settingsStore = mock<SettingsStore>()
    private val cacheStore = mock<CacheStore>()
    private val watchOnlyAccountRepo = mock<WatchOnlyAccountRepo>()
    private val widgetsStore = mock<WidgetsStore>()
    private val blocktankRepo = mock<BlocktankRepo>()
    private val activityRepo = mock<ActivityRepo>()
    private val hwWalletRepo = mock<HwWalletRepo>()
    private val lightningRepo = mock<LightningRepo>()
    private val pubkyRepo = mock<PubkyRepo>()
    private val pubkySwapsRouteRepo = mock<PubkySwapsRouteRepo>()
    private val privatePaykitRepo = mock<PrivatePaykitRepo>()
    private val privatePaykitAddressReservationRepo = mock<PrivatePaykitAddressReservationRepo>()
    private val firebaseMessaging = mock<FirebaseMessaging>()
    private val firebaseInstallations = mock<FirebaseInstallations>()
    private val completedTask = mock<Task<Void>> {
        on { isComplete } doReturn true
    }
    private val migrationService = mock<MigrationService>()
    private val wakeRepo = mock<WakeRepo>()
    private val paykitSdkService = PaykitSdkService(mock(), keychain, mock(), settingsStore = mock()) { mock() }
    private val privatePaykitRepoProvider = Provider { privatePaykitRepo }
    private val watchLinkRepo = mock<WatchLinkRepo>()

    private lateinit var sut: WipeWalletUseCase

    private var onWipeCalled = false
    private var onSetWalletExistsStateCalled = false

    @Before
    fun setUp() {
        whenever { lightningRepo.stop() }.thenReturn(Result.success(Unit))
        whenever { usdtRepo.wipe(any()) }.doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(0).invoke()
            Result.success(Unit)
        }
        whenever { lightningRepo.wipeStorage(0) }.thenReturn(Result.success(Unit))
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(LightningState()))
        whenever { pubkyRepo.removeBitkitPaymentEndpoints() }.thenReturn(Result.success(Unit))
        whenever { privatePaykitRepo.removePublishedEndpointsForCleanup(any()) }.thenReturn(Result.success(Unit))
        whenever { privatePaykitRepo.closeAndClear() }.thenReturn(Result.success(Unit))
        whenever { privatePaykitAddressReservationRepo.clear() }.thenReturn(Unit)
        whenever { wakeRepo.unregister() }.thenReturn(Result.success(Unit))
        whenever(firebaseMessaging.unregister()).thenReturn(completedTask)
        whenever(firebaseInstallations.delete()).thenReturn(completedTask)
        onWipeCalled = false
        onSetWalletExistsStateCalled = false

        sut = WipeWalletUseCase(
            backupRepo = backupRepo,
            keychain = keychain,
            coreService = coreService,
            usdtRepo = usdtRepo,
            paykitUsdtPaymentRepo = paykitUsdtPaymentRepo,
            paykitReceiptRepo = mock(),
            db = db,
            settingsStore = settingsStore,
            cacheStore = cacheStore,
            watchOnlyAccountRepo = watchOnlyAccountRepo,
            widgetsStore = widgetsStore,
            blocktankRepo = blocktankRepo,
            activityRepo = activityRepo,
            hwWalletRepo = hwWalletRepo,
            lightningRepo = lightningRepo,
            pubkyRepo = pubkyRepo,
            pubkySwapsRouteRepo = pubkySwapsRouteRepo,
            privatePaykitRepo = privatePaykitRepoProvider,
            privatePaykitAddressReservationRepo = privatePaykitAddressReservationRepo,
            firebaseMessaging = firebaseMessaging,
            firebaseInstallations = firebaseInstallations,
            migrationService = migrationService,
            paykitSdkService = paykitSdkService,
            connectionRecovery = connectionRecoveryFixture(settingsStore),
            wakeRepo = wakeRepo,
            watchLinkRepo = Provider { watchLinkRepo },
        )
    }

    @Test
    fun `invoke should reset all app state in correct order`() = runTest {
        val result = sut.invoke(
            resetWalletState = { onWipeCalled = true },
            onSuccess = { onSetWalletExistsStateCalled = true },
        )

        assertTrue(result.isSuccess)
        val inOrder = inOrder(
            backupRepo,
            keychain,
            coreService,
            usdtRepo,
            paykitUsdtPaymentRepo,
            db,
            settingsStore,
            cacheStore,
            watchOnlyAccountRepo,
            widgetsStore,
            blocktankRepo,
            activityRepo,
            hwWalletRepo,
            lightningRepo,
            pubkyRepo,
            pubkySwapsRouteRepo,
            privatePaykitRepo,
            privatePaykitAddressReservationRepo,
            migrationService,
            wakeRepo,
            watchLinkRepo,
            firebaseMessaging,
            firebaseInstallations,
        )
        inOrder.verify(backupRepo).setWiping(true)
        inOrder.verify(lightningRepo).setWiping(true)
        inOrder.verify(backupRepo).reset()
        inOrder.verify(lightningRepo).stop()
        inOrder.verify(privatePaykitRepo).removePublishedEndpointsForCleanup(any())
        inOrder.verify(pubkyRepo).removeBitkitPaymentEndpoints()
        inOrder.verify(privatePaykitRepo).closeAndClear()
        inOrder.verify(wakeRepo).unregister()
        inOrder.verify(watchLinkRepo).forget()
        inOrder.verify(firebaseMessaging).unregister()
        inOrder.verify(firebaseInstallations).delete()
        inOrder.verify(lightningRepo).wipeStorage(0)
        inOrder.verify(pubkySwapsRouteRepo).resetForWipe()
        inOrder.verify(migrationService).setNeedsPostMigrationSync(false)
        inOrder.verify(migrationService).cleanupAfterMigration()
        inOrder.verify(privatePaykitAddressReservationRepo).clear()
        inOrder.verify(pubkyRepo).wipeLocalState()
        inOrder.verify(usdtRepo).wipe(any())
        inOrder.verify(keychain).wipe()
        inOrder.verify(backupRepo).reset()
        inOrder.verify(paykitUsdtPaymentRepo).resetForWipe()
        inOrder.verify(coreService).wipeData()
        inOrder.verify(db).clearAllTables()
        inOrder.verify(settingsStore).reset()
        inOrder.verify(cacheStore).reset()
        inOrder.verify(watchOnlyAccountRepo).clear()
        inOrder.verify(widgetsStore).reset()
        inOrder.verify(watchLinkRepo).clearPairPrompts()
        inOrder.verify(blocktankRepo).resetState()
        inOrder.verify(activityRepo).resetState()
        inOrder.verify(hwWalletRepo).resetState()
        inOrder.verify(migrationService).markMigrationChecked()
        assertTrue(onWipeCalled)
        assertTrue(onSetWalletExistsStateCalled)
        inOrder.verify(lightningRepo).setWiping(false)
        inOrder.verify(backupRepo).setWiping(false)
    }

    @Test
    fun `invoke should reject a second wipe while one is in flight`() = runTest {
        val release = CompletableDeferred<Unit>()
        whenever { lightningRepo.stop() }.doSuspendableAnswer {
            release.await()
            Result.success(Unit)
        }
        var first: Result<Unit>? = null
        val job = launch { first = sut.invoke(resetWalletState = {}, onSuccess = {}) }
        runCurrent()

        val second = sut.invoke(resetWalletState = {}, onSuccess = {})

        assertIs<WipeAlreadyInProgress>(second.exceptionOrNull())
        release.complete(Unit)
        job.join()
        assertTrue(requireNotNull(first).isSuccess)
        verify(lightningRepo).stop()
    }

    @Test
    fun `invoke should fail without wiping and restart observers when node stop fails while running`() = runTest {
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)))
        whenever { lightningRepo.stop() }.thenReturn(Result.failure(RuntimeException("stop failed")))

        val result = sut.invoke(
            resetWalletState = { onWipeCalled = true },
            onSuccess = { onSetWalletExistsStateCalled = true },
        )

        assertTrue(result.isFailure)
        val inOrder = inOrder(backupRepo)
        inOrder.verify(backupRepo).setWiping(false)
        inOrder.verify(backupRepo).startObservingBackups()
        verify(lightningRepo, never()).wipeStorage(any())
        verify(keychain, never()).wipe()
        verify(db, never()).clearAllTables()
        assertFalse(onWipeCalled)
        assertFalse(onSetWalletExistsStateCalled)
    }

    @Test
    fun `invoke should continue when address reservation clear fails`() = runTest {
        whenever { privatePaykitAddressReservationRepo.clear() }.thenThrow(RuntimeException("clear failed"))

        val result = sut.invoke(
            resetWalletState = { onWipeCalled = true },
            onSuccess = { onSetWalletExistsStateCalled = true },
        )

        assertTrue(result.isSuccess)
        verify(keychain).wipe()
        assertTrue(onSetWalletExistsStateCalled)
    }

    @Test
    fun `invoke should fail after wiping the rest when keychain wipe fails`() = runTest {
        whenever(keychain.wipe()).thenThrow(RuntimeException("keystore write failed"))

        val result = sut.invoke(
            resetWalletState = { onWipeCalled = true },
            onSuccess = { onSetWalletExistsStateCalled = true },
        )

        assertIs<WipeIncomplete>(result.exceptionOrNull())
        verify(backupRepo, times(2)).reset()
        verify(lightningRepo).wipeStorage(0)
        verify(db).clearAllTables()
        verify(settingsStore).reset()
        assertTrue(onWipeCalled)
        assertFalse(onSetWalletExistsStateCalled)
    }

    @Test
    fun `invoke should pass walletIndex to lightningRepo wipeStorage`() = runTest {
        val walletIndex = 5
        whenever { lightningRepo.wipeStorage(walletIndex) }.thenReturn(Result.success(Unit))

        val result = sut.invoke(
            walletIndex = walletIndex,
            resetWalletState = { onWipeCalled = true },
            onSuccess = { onSetWalletExistsStateCalled = true },
        )

        assertTrue(result.isSuccess)
        verify(lightningRepo).wipeStorage(walletIndex)
    }

    @Test
    fun `invoke should set wiping to false even on failure`() = runTest {
        whenever { lightningRepo.stop() }.thenReturn(Result.failure(RuntimeException("Test error")))

        val result = sut.invoke(
            resetWalletState = { onWipeCalled = true },
            onSuccess = { onSetWalletExistsStateCalled = true },
        )

        assertTrue(result.isFailure)
        verify(backupRepo).setWiping(true)
        verify(backupRepo).setWiping(false)
    }

    @Test
    fun `invoke should set wiping to false when cancelled`() = runTest {
        whenever(keychain.wipe()).thenThrow(CancellationException("Cancelled"))

        assertFailsWith<CancellationException> {
            sut.invoke(
                resetWalletState = { onWipeCalled = true },
                onSuccess = { onSetWalletExistsStateCalled = true },
            )
        }

        verify(backupRepo).setWiping(true)
        verify(backupRepo).setWiping(false)
    }

    @Test
    fun `invoke should continue when endpoint cleanup fails`() = runTest {
        whenever { pubkyRepo.removeBitkitPaymentEndpoints() }.thenReturn(
            Result.failure(RuntimeException("Cleanup failed")),
        )

        val result = sut.invoke(
            resetWalletState = { onWipeCalled = true },
            onSuccess = { onSetWalletExistsStateCalled = true },
        )

        assertTrue(result.isSuccess)
        verify(pubkyRepo).wipeLocalState()
        verify(keychain).wipe()
        verify(backupRepo).setWiping(false)
    }

    @Test
    fun `invoke should continue when private endpoint cleanup fails`() = runTest {
        whenever { privatePaykitRepo.removePublishedEndpointsForCleanup(any()) }.thenReturn(
            Result.failure(RuntimeException("Private cleanup failed")),
        )

        val result = sut.invoke(
            resetWalletState = { onWipeCalled = true },
            onSuccess = { onSetWalletExistsStateCalled = true },
        )

        assertTrue(result.isSuccess)
        verify(privatePaykitRepo).closeAndClear()
        verify(pubkyRepo).wipeLocalState()
        verify(keychain).wipe()
        verify(backupRepo).setWiping(false)
    }

    @Test
    fun `invoke should unregister the wake device before wiping the keychain and continue when it fails`() = runTest {
        whenever { wakeRepo.unregister() }.thenReturn(Result.failure(RuntimeException("Gateway unreachable")))

        val result = sut.invoke(
            resetWalletState = { onWipeCalled = true },
            onSuccess = { onSetWalletExistsStateCalled = true },
        )

        assertTrue(result.isSuccess)
        val inOrder = inOrder(wakeRepo, keychain)
        inOrder.verify(wakeRepo).unregister()
        inOrder.verify(keychain).wipe()
        verify(backupRepo).setWiping(false)
    }

    @Test
    fun `invoke should await the FCM unregister and finish the wipe when it fails`() = runTest {
        val failedTask = mock<Task<Void>> {
            on { isComplete } doReturn true
            on { exception } doReturn RuntimeException("FCM unreachable")
        }
        whenever(firebaseMessaging.unregister()).thenReturn(failedTask)

        val result = sut.invoke(resetWalletState = {}, onSuccess = {})

        assertTrue(result.isSuccess)
        verify(failedTask).exception
        verify(firebaseInstallations).delete()
        verify(coreService).wipeData()
    }

    @Test
    fun `invoke should move on when the FCM unregister never answers`() = runTest {
        whenever(firebaseMessaging.unregister()).thenReturn(mock<Task<Void>>())

        val result = sut.invoke(resetWalletState = {}, onSuccess = {})

        assertTrue(result.isSuccess)
        verify(firebaseInstallations).delete()
        verify(coreService).wipeData()
    }

    @Test
    fun `invoke should fail before wiping local state when LDK storage wipe fails`() = runTest {
        val error = RuntimeException("Lightning wipe failed")
        whenever { lightningRepo.wipeStorage(0) }.thenReturn(Result.failure(error))

        val result = sut.invoke(
            resetWalletState = { onWipeCalled = true },
            onSuccess = { onSetWalletExistsStateCalled = true },
        )

        assertTrue(result.isFailure)
        verify(privatePaykitRepo).closeAndClear()
        verify(keychain, never()).wipe()
        verify(db, never()).clearAllTables()
        assertFalse(onWipeCalled)
        assertFalse(onSetWalletExistsStateCalled)
    }

    @Test
    fun `invoke should clear migration data before wiping the keychain`() = runTest {
        val result = sut.invoke(
            resetWalletState = { onWipeCalled = true },
            onSuccess = { onSetWalletExistsStateCalled = true },
        )

        assertTrue(result.isSuccess)
        val inOrder = inOrder(migrationService, keychain)
        inOrder.verify(migrationService).setNeedsPostMigrationSync(false)
        inOrder.verify(migrationService).cleanupAfterMigration()
        inOrder.verify(keychain).wipe()
    }

    @Test
    fun `invoke should mark migration checked when migration data clear fails`() = runTest {
        whenever { migrationService.cleanupAfterMigration() }.thenThrow(RuntimeException("clear failed"))

        val result = sut.invoke(
            resetWalletState = { onWipeCalled = true },
            onSuccess = { onSetWalletExistsStateCalled = true },
        )

        assertTrue(result.isSuccess)
        verify(migrationService).markMigrationChecked()
        assertTrue(onSetWalletExistsStateCalled)
    }

    @Test
    fun `invoke should clear post-migration sync flag even when migration data clear fails`() = runTest {
        whenever { migrationService.cleanupAfterMigration() }.thenThrow(RuntimeException("clear failed"))

        val result = sut.invoke(
            resetWalletState = { onWipeCalled = true },
            onSuccess = { onSetWalletExistsStateCalled = true },
        )

        assertTrue(result.isSuccess)
        verify(migrationService).setNeedsPostMigrationSync(false)
        verify(migrationService).markMigrationChecked()
    }

    @Test
    fun `invoke should clear migration data and finish when post-migration sync flag clear fails`() = runTest {
        whenever { migrationService.setNeedsPostMigrationSync(false) }.thenThrow(RuntimeException("flag failed"))

        val result = sut.invoke(
            resetWalletState = { onWipeCalled = true },
            onSuccess = { onSetWalletExistsStateCalled = true },
        )

        assertTrue(result.isSuccess)
        verify(migrationService).cleanupAfterMigration()
        verify(migrationService).markMigrationChecked()
        assertTrue(onSetWalletExistsStateCalled)
    }

    @Test
    fun `invoke should complete the wipe when database clear fails`() = runTest {
        whenever(db.clearAllTables()).thenThrow(RuntimeException("DB clear failed"))

        val result = sut.invoke(
            resetWalletState = { onWipeCalled = true },
            onSuccess = { onSetWalletExistsStateCalled = true },
        )

        assertTrue(result.isSuccess)
        verify(settingsStore).reset()
        verify(keychain).wipe()
        assertTrue(onWipeCalled)
        assertTrue(onSetWalletExistsStateCalled)
    }
}
