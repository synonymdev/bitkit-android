package to.bitkit.usecases

import android.content.Context
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import com.google.android.gms.tasks.Task
import com.google.firebase.installations.FirebaseInstallations
import com.google.firebase.messaging.FirebaseMessaging
import com.synonym.bitkitcore.AddressType
import com.synonym.paykit.NativeWallet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.reset
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.async.ServiceQueue
import to.bitkit.data.AppDb
import to.bitkit.data.CacheStore
import to.bitkit.data.ContactPhotos
import to.bitkit.data.PrivatePaykitReservationData
import to.bitkit.data.PrivatePaykitReservationSerializer
import to.bitkit.data.PrivatePaykitReservationStore
import to.bitkit.data.ProfileRemovalPending
import to.bitkit.data.ProfileRemovalScope
import to.bitkit.data.ProfileRemovalSerializer
import to.bitkit.data.ProfileRemovalState
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.PubkyStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.WalletResetRecovery
import to.bitkit.data.WidgetsStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.profileRemovalCorruptionHandler
import to.bitkit.ext.WipeDrainTimeout
import to.bitkit.models.NodeLifecycleState
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.BlocktankRepo
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.PaykitLegacyImport
import to.bitkit.repositories.PrivatePaykitAddressReservationRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySwapsRouteRepo
import to.bitkit.repositories.QuickPayRepo
import to.bitkit.repositories.UsdtRepo
import to.bitkit.repositories.WakeRepo
import to.bitkit.repositories.WatchLinkRepo
import to.bitkit.repositories.WatchOnlyAccountRepo
import to.bitkit.services.AddressDerivationInfo
import to.bitkit.services.CoreService
import to.bitkit.services.MigrationService
import to.bitkit.services.paykit.PaykitRequestCheck
import to.bitkit.services.paykit.PaykitRingSignIn
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.connectionRecoveryFixture
import to.bitkit.test.forEachCase
import to.bitkit.ui.screens.paymentrequests.PaymentRequestPresenter
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import javax.inject.Provider
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTime::class)
class WipeWalletUseCaseTest : BaseUnitTest() {
    private companion object {
        val REMOTE_CALL_DURATION = 1.minutes
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val backupRepo = mock<BackupRepo>()
    private val keychain = mock<Keychain>()
    private val pubkySwapsRouteRepo = mock<PubkySwapsRouteRepo>()
    private val coreService = mock<CoreService>()
    private val usdtRepo = mock<UsdtRepo>()
    private val db = mock<AppDb>()
    private val settingsStore = mock<SettingsStore>()
    private val connectionRecovery = connectionRecoveryFixture(settingsStore)
    private val cacheStore = mock<CacheStore>()
    private val watchOnlyAccountRepo = mock<WatchOnlyAccountRepo>()
    private val widgetsStore = mock<WidgetsStore>()
    private val blocktankRepo = mock<BlocktankRepo>()
    private val activityRepo = mock<ActivityRepo>()
    private val hwWalletRepo = mock<HwWalletRepo>()
    private val lightningRepo = mock<LightningRepo>()
    private val pubkyRepo = mock<PubkyRepo>()
    private val pubkyStore = mock<PubkyStore>()
    private val contactPhotos = mock<ContactPhotos>()
    private val profileRemovalStore = ProfileRemovalStore.inMemoryForTesting()
    private val paykitWalletService = mock<PaykitWalletService>()
    private val privatePaykitAddressReservationRepo = mock<PrivatePaykitAddressReservationRepo>()
    private val firebaseMessaging = mock<FirebaseMessaging>()
    private val firebaseInstallations = mock<FirebaseInstallations>()
    private val completedTask = mock<Task<Void>> {
        on { isComplete } doReturn true
    }
    private val migrationService = mock<MigrationService>()
    private val wakeRepo = mock<WakeRepo>()
    private val watchLinkRepo = mock<WatchLinkRepo>()
    private val filesDir by lazy { folder.newFolder("files") }
    private val context = mock<Context>()
    private val paymentRequestPresenter = mock<PaymentRequestPresenter>()
    private val paykitRequestCheck = mock<PaykitRequestCheck>()
    private val paykitLegacyImport = mock<PaykitLegacyImport>()
    private val quickPayRepo = mock<QuickPayRepo>()

    private lateinit var sut: WipeWalletUseCase

    private var tearDownError: Throwable? = null
    private var onWipeCalled = false
    private var onSetWalletExistsStateCalled = false

    private val retainedKeys = setOf(Keychain.Key.PIN, Keychain.Key.PIN_ATTEMPTS_REMAINING)

    @Before
    fun setUp() {
        whenever(context.applicationContext).thenReturn(context)
        whenever(context.filesDir).thenReturn(filesDir)
        whenever { paykitWalletService.tearingDown<Any?>(any()) }.doSuspendableAnswer {
            tearDownError?.let { error -> throw error }
            it.getArgument<suspend () -> Any?>(0).invoke()
        }
        whenever { pubkyRepo.withWalletWipeAdmission<Unit>(any()) }.doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(0).invoke()
        }
        whenever { lightningRepo.stop() }.thenReturn(Result.success(Unit))
        whenever { coreService.wipeData() }.thenReturn(Result.success(Unit))
        whenever { usdtRepo.wipe(any()) }.doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(0).invoke()
            Result.success(Unit)
        }
        whenever { lightningRepo.wipeStorage(0) }.thenReturn(Result.success(Unit))
        whenever { hwWalletRepo.resetState() }.thenReturn(Result.success(Unit))
        whenever { migrationService.removeLegacyAppData() }.thenReturn(Result.success(Unit))
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(LightningState()))
        whenever { pubkyRepo.removeLegacyPaymentEndpoints() }.thenReturn(Result.success(true))
        whenever { privatePaykitAddressReservationRepo.clear() }.thenReturn(Unit)
        whenever { wakeRepo.unregister() }.thenReturn(Result.success(Unit))
        whenever(firebaseMessaging.unregister()).thenReturn(completedTask)
        whenever(firebaseInstallations.delete()).thenReturn(completedTask)
        onWipeCalled = false
        onSetWalletExistsStateCalled = false

        sut = createSut()
    }

    private fun createSut(
        reservations: PrivatePaykitAddressReservationRepo = privatePaykitAddressReservationRepo,
        removalStore: ProfileRemovalStore = profileRemovalStore,
    ) = WipeWalletUseCase(
        context = context,
        bgDispatcher = testDispatcher,
        backupRepo = backupRepo,
        keychain = keychain,
        coreService = coreService,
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
        pubkyStore = pubkyStore,
        contactPhotos = contactPhotos,
        pubkySwapsRouteRepo = pubkySwapsRouteRepo,
        privatePaykitAddressReservationRepo = reservations,
        paykitWalletService = paykitWalletService,
        firebaseMessaging = firebaseMessaging,
        firebaseInstallations = firebaseInstallations,
        migrationService = migrationService,
        usdtRepo = usdtRepo,
        profileRemovalStore = removalStore,
        connectionRecovery = connectionRecovery,
        wakeRepo = wakeRepo,
        watchLinkRepo = Provider { watchLinkRepo },
        paymentRequestPresenter = Provider { paymentRequestPresenter },
        paykitRequestCheck = Provider { paykitRequestCheck },
        paykitLegacyImport = Provider { paykitLegacyImport },
        quickPayRepo = quickPayRepo,
    )

    @Test
    fun `wallet wipe drains the queued receipt before SDK cleanup and credential deletion`() = test {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val rejected = CompletableDeferred<Boolean>()
        var receiptWritten = false
        val receipt = launch {
            connectionRecovery.withReceiptOperation { owner ->
                ServiceQueue.CORE.background {
                    entered.complete(Unit)
                    release.await()
                    rejected.complete(
                        runCatching { owner.commitReceiptState { receiptWritten = true } }
                            .exceptionOrNull() is CancellationException
                    )
                }
            }
        }
        entered.await()
        val wipe = async {
            sut.invoke(
                resetWalletState = { onWipeCalled = true },
                onSuccess = { onSetWalletExistsStateCalled = true },
            )
        }
        // The wipe first removes the v0.1 endpoints, which needs no drain; it has begun once no owner is admitted.
        while (connectionRecovery.currentGeneration() != null) yield()
        verify(keychain, never()).wipe(any())
        verify(paykitWalletService, never()).wipe()
        verify(lightningRepo, never()).stop()
        assertFalse(wipe.isCompleted)
        release.complete(Unit)
        assertTrue(rejected.await())
        receipt.join()
        assertTrue(wipe.await().isSuccess)
        assertFalse(receiptWritten)
        verify(keychain).wipe(retainedKeys)
        assertTrue(onWipeCalled)
        assertTrue(onSetWalletExistsStateCalled)
        assertNull(profileRemovalStore.pendingAttempt())
    }

    @Test
    fun `wipe replaces unreadable reservations after key acknowledgement before profile cleanup`() = test {
        val file = folder.newFile("reservations").also { it.writeText("{broken") }
        val storage = DataStoreFactory.create(PrivatePaykitReservationSerializer, scope = backgroundScope) { file }
        val store = mock<PrivatePaykitReservationStore>()
        whenever(store.data).thenReturn(storage.data)
        whenever(store.update(any())).doSuspendableAnswer {
            val transform = it.getArgument<(PrivatePaykitReservationData) -> PrivatePaykitReservationData>(0)
            storage.updateData { current -> transform(current) }
            Unit
        }
        whenever(store.reset()).doSuspendableAnswer {
            verify(keychain).wipe(retainedKeys)
            storage.updateData { PrivatePaykitReservationData() }
            Unit
        }
        whenever(settingsStore.data).thenReturn(MutableStateFlow(SettingsData()))
        val reservations = PrivatePaykitAddressReservationRepo(
            testDispatcher,
            store,
            settingsStore,
            coreService,
            lightningRepo,
            cacheStore,
            keychain,
            backupRepo = { mock() },
        )
        val contact = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        whenever(lightningRepo.newAddressInfoForType(AddressType.P2WPKH)).thenReturn(
            Result.success(AddressDerivationInfo("bcrt1qterdweva9vextackckt6pjy0mmuc54g87g6lsq", 1)),
        )
        assertTrue(reservations.newContactAddress(contact).isFailure)
        assertFalse(storage.data.first().receiptSourceReadable)
        whenever { paykitWalletService.wipe() }.doSuspendableAnswer {
            assertTrue(storage.data.first().receiptSourceReadable)
        }
        assertTrue(createSut(reservations = reservations).invoke(resetWalletState = {}, onSuccess = {}).isSuccess)
        assertEquals(PrivatePaykitReservationData(), storage.data.first())
        assertNull(profileRemovalStore.pendingAttempt())
    }

    @Test
    fun `pending restart wipe skips remote cleanup and only clears marker after local acknowledgement`() = test {
        val id = UUID.randomUUID().toString()
        profileRemovalStore.withAccess(id, ProfileRemovalScope.WALLET_WIPE) {
            profileRemovalStore.begin(id)
            profileRemovalStore.beginLocalCleanup()
        }
        whenever { paykitWalletService.wipe() }.doSuspendableAnswer {
            assertEquals(id, profileRemovalStore.pendingAttempt())
            verify(keychain).wipe(retainedKeys)
        }
        assertTrue(sut.invoke(resetWalletState = {}, onSuccess = {}).isSuccess)
        assertNull(profileRemovalStore.pendingAttempt())
        verify(wakeRepo, never()).unregister()
        verify(firebaseMessaging, never()).unregister()
        // The watch is still unpaired while its link keys exist.
        inOrder(watchLinkRepo, keychain) {
            verify(watchLinkRepo).forget()
            verify(keychain).wipe(retainedKeys)
        }
    }

    @Test
    fun `a sign-in waiting for Ring and the session of its app end while the keychain still holds them`() = test {
        val ringSignIn = mock<PaykitRingSignIn<NativeWallet>>()
        whenever(paykitWalletService.ringSignIn).thenReturn(ringSignIn)

        assertTrue(sut.invoke(resetWalletState = {}, onSuccess = {}).isSuccess)

        inOrder(paykitWalletService, ringSignIn, keychain) {
            verify(paykitWalletService).shutdown()
            verify(ringSignIn).cancel()
            verify(ringSignIn).endSession()
            verify(keychain).wipe(retainedKeys)
        }
    }

    @Test
    fun `pending restart wipe stopped before its local wipe runs the remote cleanup again`() = test {
        val id = UUID.randomUUID().toString()
        profileRemovalStore.withAccess(id, ProfileRemovalScope.WALLET_WIPE) { profileRemovalStore.begin(id) }

        assertTrue(sut.invoke(resetWalletState = {}, onSuccess = {}).isSuccess)

        assertNull(profileRemovalStore.pendingAttempt())
        inOrder(pubkyRepo, wakeRepo, keychain) {
            verify(pubkyRepo).removeLegacyPaymentEndpoints()
            verify(wakeRepo).unregister()
            verify(keychain).wipe(retainedKeys)
        }
    }

    @Test
    fun `a reset taking over a profile removal whose local cleanup began runs the remote cleanup`() = test {
        val id = UUID.randomUUID().toString()
        profileRemovalStore.withAccess(id, ProfileRemovalScope.PROFILE) {
            profileRemovalStore.begin(id)
            profileRemovalStore.beginLocalCleanup()
        }
        var isStopped = true
        whenever { wakeRepo.unregister() }.doSuspendableAnswer {
            if (isStopped) throw CancellationException("stopped")
            Result.success(Unit)
        }
        runCatching { sut.invoke(resetWalletState = {}, onSuccess = {}) }
        isStopped = false
        clearInvocations(wakeRepo)

        assertTrue(sut.invoke(resetWalletState = {}, onSuccess = {}).isSuccess)

        verify(wakeRepo).unregister()
    }

    @Test
    fun `explicit reset from corrupt marker attempts the remote cleanup before erasing credentials`() = test {
        val file = folder.newFile("corrupt-removal.json").also { it.writeText("broken") }
        val storage = DataStoreFactory.create(
            serializer = ProfileRemovalSerializer,
            corruptionHandler = profileRemovalCorruptionHandler(),
            scope = backgroundScope,
            produceFile = { file },
        )
        val removalStore = ProfileRemovalStore(storage)
        val recovery = assertIs<WalletResetRecovery.Unreadable>(removalStore.walletResetRecovery.first())
        whenever { wakeRepo.unregister() }.doSuspendableAnswer {
            assertEquals(recovery.attemptId, removalStore.pendingAttempt())
            assertEquals(ProfileRemovalScope.WALLET_WIPE, storage.data.first().scope)
            Result.success(Unit)
        }

        val result = createSut(removalStore = removalStore).invoke(
            resetWalletState = {},
            onSuccess = {},
            expectedPendingAttemptId = recovery.attemptId,
        )

        assertTrue(result.isSuccess)
        inOrder(wakeRepo, keychain) {
            verify(wakeRepo).unregister()
            verify(keychain).wipe(retainedKeys)
        }
        assertNull(removalStore.pendingAttempt())
    }

    @Test
    fun `paykit store failure retains marker and suppresses completion callbacks`() = test {
        whenever { paykitWalletService.wipe() }.thenThrow(IllegalStateException("disk"))
        assertTrue(
            sut.invoke(
                resetWalletState = { onWipeCalled = true },
                onSuccess = { onSetWalletExistsStateCalled = true }
            ).isFailure
        )
        verify(keychain).wipe(retainedKeys)
        assertNotNull(profileRemovalStore.pendingAttempt())
        assertFalse(onWipeCalled)
        assertFalse(onSetWalletExistsStateCalled)
    }

    @Test
    fun `profile metadata failure retains recovery after credentials were wiped`() = test {
        val failure = IllegalStateException("profile persistence unavailable")
        whenever { pubkyRepo.wipeLocalState() }.thenThrow(failure)

        val result = sut.invoke(
            resetWalletState = { onWipeCalled = true },
            onSuccess = { onSetWalletExistsStateCalled = true },
        )

        assertEquals(failure.message, assertIs<WipeIncomplete>(result.exceptionOrNull()).cause?.message)
        verify(keychain).wipe(retainedKeys)
        verify(privatePaykitAddressReservationRepo).clear()
        assertNotNull(profileRemovalStore.pendingAttempt())
        assertFalse(onWipeCalled)
        assertFalse(onSetWalletExistsStateCalled)
    }

    @Test
    fun `core cleanup refusal retains wipe marker and blocks success`() = test {
        whenever { coreService.wipeData() }.thenReturn(Result.failure(IllegalStateException("core unavailable")))
        val result = sut.invoke(
            resetWalletState = { onWipeCalled = true },
            onSuccess = { onSetWalletExistsStateCalled = true },
        )
        assertTrue(result.isFailure)
        assertNotNull(profileRemovalStore.pendingAttempt())
        assertFalse(onWipeCalled)
        assertFalse(onSetWalletExistsStateCalled)
    }

    @Test
    fun `settings failure after credential teardown retains recovery without success`() = test {
        val failure = IllegalStateException("settings persistence unavailable")
        whenever { settingsStore.reset() }.thenThrow(failure)

        val result = sut.invoke(
            resetWalletState = { onWipeCalled = true },
            onSuccess = { onSetWalletExistsStateCalled = true },
        )

        assertEquals(failure, assertIs<WipeStepFailed>(assertIs<WipeIncomplete>(result.exceptionOrNull()).cause).cause)
        verify(keychain).wipe(retainedKeys)
        verify(pubkyRepo).wipeLocalState()
        verify(privatePaykitAddressReservationRepo).clear()
        assertNotNull(profileRemovalStore.pendingAttempt())
        assertFalse(onWipeCalled)
        assertFalse(onSetWalletExistsStateCalled)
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
            db,
            settingsStore,
            cacheStore,
            quickPayRepo,
            watchOnlyAccountRepo,
            widgetsStore,
            blocktankRepo,
            activityRepo,
            hwWalletRepo,
            lightningRepo,
            pubkyRepo,
            pubkyStore,
            contactPhotos,
            privatePaykitAddressReservationRepo,
            paykitWalletService,
            pubkySwapsRouteRepo,
            migrationService,
            wakeRepo,
            watchLinkRepo,
            paymentRequestPresenter,
            paykitRequestCheck,
            paykitLegacyImport,
            firebaseMessaging,
            firebaseInstallations,
        )
        inOrder.verify(backupRepo).setWiping(true)
        inOrder.verify(lightningRepo).setWiping(true)
        inOrder.verify(pubkyRepo).removeLegacyPaymentEndpoints()
        inOrder.verify(paykitWalletService).closeForWipe(withdraws = true)
        inOrder.verify(pubkyRepo).withWalletWipeAdmission<Unit>(any())
        inOrder.verify(backupRepo).reset()
        inOrder.verify(paykitWalletService).tearingDown<Any?>(any())
        inOrder.verify(lightningRepo).stop()
        inOrder.verify(wakeRepo).unregister()
        inOrder.verify(firebaseMessaging).unregister()
        inOrder.verify(firebaseInstallations).delete()
        inOrder.verify(lightningRepo).wipeStorage(0)
        inOrder.verify(migrationService).setNeedsPostMigrationSync(false)
        inOrder.verify(migrationService).cleanupAfterMigration()
        inOrder.verify(watchLinkRepo).forget()
        inOrder.verify(paykitWalletService).shutdown()
        inOrder.verify(pubkySwapsRouteRepo).resetForWipe()
        inOrder.verify(pubkySwapsRouteRepo).awaitStoppedWork()
        inOrder.verify(paykitRequestCheck).resetForWipe()
        inOrder.verify(paymentRequestPresenter).resetForWipe()
        inOrder.verify(paykitLegacyImport).resetForWipe()
        inOrder.verify(usdtRepo).wipe(any())
        inOrder.verify(keychain).wipe(retainedKeys)
        inOrder.verify(privatePaykitAddressReservationRepo).clear()
        inOrder.verify(pubkyRepo).wipeLocalState()
        inOrder.verify(pubkyStore).clear()
        inOrder.verify(contactPhotos).clear()
        inOrder.verify(paykitWalletService).wipe()
        inOrder.verify(coreService).wipeData()
        inOrder.verify(db).clearAllTables()
        inOrder.verify(settingsStore).reset()
        inOrder.verify(quickPayRepo).resetForWipe()
        inOrder.verify(cacheStore).reset()
        inOrder.verify(watchOnlyAccountRepo).clear()
        inOrder.verify(widgetsStore).reset()
        inOrder.verify(watchLinkRepo).clearPairPrompts()
        inOrder.verify(blocktankRepo).resetState()
        inOrder.verify(activityRepo).resetState()
        inOrder.verify(hwWalletRepo).resetState()
        inOrder.verify(migrationService).markMigrationChecked()
        inOrder.verify(keychain).delete(Keychain.Key.PIN.name)
        inOrder.verify(keychain).delete(Keychain.Key.PIN_ATTEMPTS_REMAINING.name)
        inOrder.verify(keychain).resetEncryptionKey()
        inOrder.verify(keychain).deleteWipePending()
        assertTrue(onWipeCalled)
        assertTrue(onSetWalletExistsStateCalled)
        inOrder.verify(lightningRepo).setWiping(false)
        inOrder.verify(backupRepo).setWiping(false)
    }

    @Test
    fun `a wipe erases nothing while the paykit wallet closes, and a later try withdraws nothing again`() = runTest {
        whenever { paykitWalletService.closeForWipe(withdraws = true) }.thenAnswer { throw WipeDrainTimeout() }

        assertTrue(sut.invoke(resetWalletState = {}, onSuccess = {}).isFailure)

        verify(paykitWalletService).closeForWipe(withdraws = true)
        verify(pubkyRepo, never()).withWalletWipeAdmission<Unit>(any())
        verify(keychain, never()).wipe(any())

        assertTrue(sut.invoke(resetWalletState = {}, onSuccess = {}, isFirstTry = false).isSuccess)

        inOrder(paykitWalletService, pubkyRepo, keychain) {
            verify(paykitWalletService).closeForWipe(withdraws = false)
            verify(pubkyRepo).withWalletWipeAdmission<Unit>(any())
            verify(keychain).wipe(retainedKeys)
            verify(paykitWalletService).wipe()
        }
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
    fun `invoke should report wiping while profile identity work drains`() = runTest {
        val drained = CompletableDeferred<Unit>()
        whenever { pubkyRepo.withWalletWipeAdmission<Unit>(any()) }.doSuspendableAnswer {
            drained.await()
            it.getArgument<suspend () -> Unit>(0).invoke()
        }
        val job = launch { sut.invoke(resetWalletState = {}, onSuccess = {}) }
        runCurrent()

        val wipingWhileDraining = runCatching {
            verify(backupRepo).setWiping(true)
            verify(lightningRepo).setWiping(true)
        }.isSuccess
        drained.complete(Unit)
        job.join()

        assertTrue(wipingWhileDraining, "isWiping stayed false while the wipe waited for identity work")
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
        verify(keychain, never()).wipe(any())
        verify(db, never()).clearAllTables()
        assertNull(profileRemovalStore.pendingAttempt())
        assertFalse(onWipeCalled)
        assertFalse(onSetWalletExistsStateCalled)
    }

    @Test
    fun `cancellation while stopping preserves prior recovery scope without arming a fresh wipe`() = test {
        for (pending in listOf(null, UUID.randomUUID().toString())) {
            if (pending != null) profileRemovalStore.withAccess(pending) { profileRemovalStore.begin(pending) }
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            whenever(lightningRepo.stop()).doSuspendableAnswer {
                entered.complete(Unit)
                release.await()
                Result.failure(CancellationException("Node stop cancelled"))
            }
            val wiping = launch { sut.invoke(resetWalletState = {}, onSuccess = {}) }
            entered.await()
            wiping.cancel()
            release.complete(Unit)
            wiping.join()
            assertEquals(pending, profileRemovalStore.pendingAttempt())
            // A failed pre-stop wipe must not upgrade an existing PROFILE obligation.
            if (pending != null) profileRemovalStore.withAccess(pending) { profileRemovalStore.complete(pending) }
            connectionRecovery.withReceiptOperation { it.requireCurrent() }
        }
        verify(keychain, never()).wipe(any())
        verify(lightningRepo, never()).wipeStorage(any())
    }

    @Test
    fun `invoke retains pending recovery when address reservation clear fails`() = runTest {
        whenever { privatePaykitAddressReservationRepo.clear() }.thenThrow(RuntimeException("clear failed"))

        val result = sut.invoke(
            resetWalletState = { onWipeCalled = true },
            onSuccess = { onSetWalletExistsStateCalled = true },
        )

        assertEquals("clear failed", assertIs<WipeIncomplete>(result.exceptionOrNull()).cause?.message)
        verify(keychain).wipe(retainedKeys)
        assertFalse(onSetWalletExistsStateCalled)
        assertFalse(onWipeCalled)
        assertNotNull(profileRemovalStore.pendingAttempt())
    }

    @Test
    fun `invoke should stop before settings reset and keep PIN and wipe-pending flag when keychain wipe fails`() =
        runTest {
            whenever(keychain.wipe(any())).thenThrow(RuntimeException("keystore write failed"))

            val result = sut.invoke(
                resetWalletState = { onWipeCalled = true },
                onSuccess = { onSetWalletExistsStateCalled = true },
            )

            val failure = assertIs<WipeIncomplete>(result.exceptionOrNull())
            assertEquals(WipeStep.KEYCHAIN, assertIs<WipeStepFailed>(failure.cause).step)
            verify(lightningRepo).wipeStorage(0)
            verify(settingsStore, never()).reset()
            verify(db, never()).clearAllTables()
            verify(paykitWalletService, never()).wipe()
            verify(privatePaykitAddressReservationRepo, never()).clear()
            assertNotNull(profileRemovalStore.pendingAttempt())
            verify(migrationService, never()).markMigrationChecked()
            verify(keychain, never()).delete(any())
            verify(keychain, never()).resetEncryptionKey()
            verify(keychain, never()).deleteWipePending()
            assertFalse(onWipeCalled)
            assertFalse(onSetWalletExistsStateCalled)
        }

    @Test
    fun `invoke should retain PIN, attempts and WIPE_PENDING in the bulk keychain wipe`() = runTest {
        val result = sut.invoke(resetWalletState = {}, onSuccess = {})

        assertTrue(result.isSuccess)
        verify(keychain).wipe(retainedKeys)
        verify(keychain, never()).wipe(emptySet())
    }

    @Test
    fun `invoke should delete PIN and attempts, then reset the encryption key, then clear WIPE_PENDING last`() =
        runTest {
            val result = sut.invoke(
                resetWalletState = { onWipeCalled = true },
                onSuccess = { onSetWalletExistsStateCalled = true },
            )

            assertTrue(result.isSuccess)
            val inOrder = inOrder(keychain, settingsStore, migrationService)
            inOrder.verify(keychain).wipe(retainedKeys)
            inOrder.verify(settingsStore).reset()
            inOrder.verify(migrationService).markMigrationChecked()
            inOrder.verify(keychain).delete(Keychain.Key.PIN.name)
            inOrder.verify(keychain).delete(Keychain.Key.PIN_ATTEMPTS_REMAINING.name)
            inOrder.verify(keychain).resetEncryptionKey()
            inOrder.verify(keychain).deleteWipePending()
            inOrder.verifyNoMoreInteractions()
            assertTrue(onSetWalletExistsStateCalled)
        }

    @Test
    fun `invoke should keep the PIN and wipe-pending flag when settings reset fails`() = runTest {
        whenever(settingsStore.reset()).thenThrow(RuntimeException("settings write failed"))

        val result = sut.invoke(resetWalletState = {}, onSuccess = { onSetWalletExistsStateCalled = true })

        val failure = assertIs<WipeIncomplete>(result.exceptionOrNull())
        assertEquals(WipeStep.SETTINGS, assertIs<WipeStepFailed>(failure.cause).step)
        verify(keychain).wipe(retainedKeys)
        verify(keychain, never()).delete(any())
        verify(keychain, never()).deleteWipePending()
        assertFalse(onSetWalletExistsStateCalled)
    }

    @Test
    fun `invoke should keep the wipe-pending flag when deleting the PIN fails`() = runTest {
        whenever(keychain.delete(Keychain.Key.PIN.name)).thenThrow(RuntimeException("delete failed"))

        val result = sut.invoke(resetWalletState = {}, onSuccess = { onSetWalletExistsStateCalled = true })

        val failure = assertIs<WipeIncomplete>(result.exceptionOrNull())
        assertEquals(WipeStep.PIN, assertIs<WipeStepFailed>(failure.cause).step)
        verify(keychain, never()).resetEncryptionKey()
        verify(keychain, never()).deleteWipePending()
        assertFalse(onSetWalletExistsStateCalled)
    }

    @Test
    fun `invoke should report the commit step when clearing the wipe-pending flag fails`() = runTest {
        whenever(keychain.deleteWipePending()).thenThrow(RuntimeException("delete failed"))

        val result = sut.invoke(resetWalletState = {}, onSuccess = { onSetWalletExistsStateCalled = true })

        val failure = assertIs<WipeIncomplete>(result.exceptionOrNull())
        assertEquals(WipeStep.COMMIT, assertIs<WipeStepFailed>(failure.cause).step)
        assertFalse(onSetWalletExistsStateCalled)
    }

    @Test
    fun `invoke should keep the PIN and wipe-pending flag when a hardware wallet credential is kept`() = runTest {
        whenever(hwWalletRepo.resetState()).thenReturn(Result.failure(IllegalStateException("credential file kept")))

        val result = sut.invoke(resetWalletState = {}, onSuccess = { onSetWalletExistsStateCalled = true })

        val failure = assertIs<WipeIncomplete>(result.exceptionOrNull())
        assertEquals(WipeStep.HARDWARE_WALLET, assertIs<WipeStepFailed>(failure.cause).step)
        verify(keychain, never()).delete(any())
        verify(keychain, never()).deleteWipePending()
        assertFalse(onSetWalletExistsStateCalled)
    }

    @Test
    fun `invoke should retain recovery when USDT storage wipe fails`() = runTest {
        val error = RuntimeException("usdt files locked")
        whenever(usdtRepo.wipe(any())).doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(0).invoke()
            Result.failure<Unit>(error)
        }

        val result = sut.invoke(resetWalletState = {}, onSuccess = { onSetWalletExistsStateCalled = true })

        val failure = assertIs<WipeIncomplete>(result.exceptionOrNull())
        verify(keychain).wipe(retainedKeys)
        verify(keychain, never()).deleteWipePending()
        assertTrue(generateSequence(failure.cause) { it.cause }.any { it === error })
        verify(lightningRepo).wipeStorage(0)
        verify(db, never()).clearAllTables()
        verify(settingsStore, never()).reset()
        assertFalse(onWipeCalled)
        verify(paykitWalletService, never()).wipe()
        verify(privatePaykitAddressReservationRepo, never()).clear()
        assertNotNull(profileRemovalStore.pendingAttempt())
        assertFalse(onSetWalletExistsStateCalled)
    }

    @Test
    fun `invoke should continue when wake device unregister or remote cleanup times out`() = runTest {
        whenever(pubkyRepo.removeLegacyPaymentEndpoints()).doSuspendableAnswer { awaitCancellation() }
        whenever(wakeRepo.unregister()).doSuspendableAnswer { awaitCancellation() }

        val result = sut.invoke(resetWalletState = {}, onSuccess = { onSetWalletExistsStateCalled = true })

        assertTrue(result.isSuccess)
        verify(paykitWalletService).wipe()
        verify(lightningRepo).wipeStorage(0)
        verify(keychain).deleteWipePending()
        assertTrue(onSetWalletExistsStateCalled)
    }

    @Test
    fun `invoke should remove the legacy app data before clearing the wipe-pending flag`() = runTest {
        assertTrue(sut.invoke(resetWalletState = {}, onSuccess = {}).isSuccess)

        val inOrder = inOrder(migrationService, keychain)
        inOrder.verify(migrationService).removeLegacyAppData()
        inOrder.verify(migrationService).markMigrationChecked()
        inOrder.verify(keychain).deleteWipePending()
    }

    @Test
    fun `a paykit open that never ends prevents credential deletion until a retry`() = runTest {
        tearDownError = WipeDrainTimeout()

        val attempt = sut.invoke(resetWalletState = {}, onSuccess = {})

        assertIs<WipeDrainTimeout>(attempt.exceptionOrNull())
        assertFalse(profileRemovalStore.pendingState().localCleanupStarted)
        verify(lightningRepo, never()).stop()
        verify(keychain, never()).wipe(any())
        verify(keychain, never()).deleteWipePending()
        tearDownError = null
        assertTrue(sut.invoke(resetWalletState = {}, onSuccess = {}).isSuccess)
        verify(keychain).deleteWipePending()
    }

    @Test
    fun `a wipe deletes the paykit v0_1 files nothing reads any more`() = runTest {
        val files = WipeWalletUseCase.PAYKIT_LEGACY_FILES.map {
            File(filesDir, "datastore/$it").apply {
                parentFile?.mkdirs()
                writeText("{}")
            }
        }

        sut.invoke(resetWalletState = {}, onSuccess = {})

        files.forEach { assertFalse(it.exists()) }
    }

    @Test
    fun `invoke should not wait past its bound for a remote cleanup call that ignores cancellation`() = runTest {
        whenever(wakeRepo.unregister()).doSuspendableAnswer {
            withContext(NonCancellable) { delay(REMOTE_CALL_DURATION) }
            Result.success(Unit)
        }

        val result = sut.invoke(resetWalletState = {}, onSuccess = {})

        assertTrue(result.isSuccess)
        assertTrue(testScheduler.currentTime < REMOTE_CALL_DURATION.inWholeMilliseconds)
        verify(keychain).deleteWipePending()
    }

    @Test
    fun `invoke should count a remote cleanup call cancelled on its own as a failed step`() = runTest {
        whenever(wakeRepo.unregister()).doSuspendableAnswer {
            throw CancellationException("cancelled inside the call")
        }

        val result = sut.invoke(resetWalletState = {}, onSuccess = {})

        assertTrue(result.isSuccess)
        verify(firebaseMessaging).unregister()
        verify(keychain).deleteWipePending()
    }

    @Test
    fun `a cancelled wipe cancels its remote cleanup call`() = runTest {
        val callStarted = CompletableDeferred<Unit>()
        val callEnded = CompletableDeferred<Throwable?>()
        whenever(wakeRepo.unregister()).doSuspendableAnswer {
            callStarted.complete(Unit)
            try {
                awaitCancellation()
            } catch (e: CancellationException) {
                callEnded.complete(e)
                throw e
            }
        }
        val wipe = launch { sut.invoke(resetWalletState = {}, onSuccess = {}) }
        callStarted.await()

        wipe.cancel()

        assertIs<CancellationException>(callEnded.await())
        verify(lightningRepo, never()).wipeStorage(any())
    }

    @Test
    fun `invoke should keep the PIN and wipe-pending flag when the legacy app's secrets remain`() = runTest {
        whenever(migrationService.removeLegacyAppData()).thenReturn(Result.failure(IllegalStateException("kept")))

        val result = sut.invoke(resetWalletState = {}, onSuccess = { onSetWalletExistsStateCalled = true })

        val failure = assertIs<WipeIncomplete>(result.exceptionOrNull())
        assertEquals(WipeStep.LEGACY_DATA, assertIs<WipeStepFailed>(failure.cause).step)
        verify(migrationService, never()).markMigrationChecked()
        verify(keychain, never()).delete(any())
        verify(keychain, never()).deleteWipePending()
        assertFalse(onSetWalletExistsStateCalled)
    }

    @Test
    fun `invoke should report the migration step when marking the migration checked fails`() = runTest {
        whenever(migrationService.markMigrationChecked()).thenThrow(RuntimeException("store write failed"))

        val result = sut.invoke(resetWalletState = {}, onSuccess = {})

        val failure = assertIs<WipeIncomplete>(result.exceptionOrNull())
        assertEquals(WipeStep.MIGRATION, assertIs<WipeStepFailed>(failure.cause).step)
        verify(keychain, never()).deleteWipePending()
    }

    @Test
    fun `invoke should refuse hardware wallet prompts from its start until it ends`() = runTest {
        assertTrue(sut.invoke(resetWalletState = {}, onSuccess = {}).isSuccess)

        val inOrder = inOrder(hwWalletRepo, lightningRepo)
        inOrder.verify(hwWalletRepo).setWiping(true)
        inOrder.verify(lightningRepo).stop()
        inOrder.verify(hwWalletRepo).resetState()
        inOrder.verify(hwWalletRepo).setWiping(false)
    }

    @Test
    fun `invoke resumed after each step completes`() = runTest {
        val killPoints = listOf(
            killPoint("paykit store") { doThrow(it).whenever(paykitWalletService).wipe() },
            killPoint("LDK storage") { doThrow(it).whenever(lightningRepo).wipeStorage(0) },
            killPoint("keychain") { doThrow(it).whenever(keychain).wipe(retainedKeys) },
            killPoint("core data") { doThrow(it).whenever(coreService).wipeData() },
            killPoint("settings") { doThrow(it).whenever(settingsStore).reset() },
            killPoint("migration checked") { doThrow(it).whenever(migrationService).markMigrationChecked() },
            killPoint("PIN") { doThrow(it).whenever(keychain).delete(Keychain.Key.PIN.name) },
            killPoint("attempts") { doThrow(it).whenever(keychain).delete(Keychain.Key.PIN_ATTEMPTS_REMAINING.name) },
            killPoint("encryption key") { doThrow(it).whenever(keychain).resetEncryptionKey() },
            killPoint("commit") { doThrow(it).whenever(keychain).deleteWipePending() },
        )
        val killedAfterPinDeletion = setOf("attempts", "encryption key", "commit")

        killPoints.forEachCase({ it.first }) { (name, killAt) ->
            var isPinPresent = true
            var isFlagPresent = true
            val freshProcess = {
                reset(
                    keychain,
                    coreService,
                    settingsStore,
                    migrationService,
                    pubkyRepo,
                    lightningRepo,
                    paykitWalletService,
                )
                setUp()
                whenever { keychain.delete(Keychain.Key.PIN.name) }.doSuspendableAnswer { isPinPresent = false }
                whenever { keychain.deleteWipePending() }.doSuspendableAnswer { isFlagPresent = false }
            }

            freshProcess()
            killAt(CancellationException("killed at '$name'"))
            assertFailsWith<CancellationException> { sut.invoke(resetWalletState = {}, onSuccess = {}) }

            assertTrue(isFlagPresent, name)
            assertEquals(name in killedAfterPinDeletion, !isPinPresent, name)

            freshProcess()
            val resumed = sut.invoke(resetWalletState = {}, onSuccess = { onSetWalletExistsStateCalled = true })

            assertTrue(resumed.isSuccess, name)
            assertFalse(isPinPresent, name)
            assertFalse(isFlagPresent, name)
            val inOrder = inOrder(keychain, settingsStore, migrationService)
            inOrder.verify(keychain).wipe(retainedKeys)
            inOrder.verify(settingsStore).reset()
            inOrder.verify(migrationService).markMigrationChecked()
            inOrder.verify(keychain).delete(Keychain.Key.PIN.name)
            inOrder.verify(keychain).delete(Keychain.Key.PIN_ATTEMPTS_REMAINING.name)
            inOrder.verify(keychain).resetEncryptionKey()
            inOrder.verify(keychain).deleteWipePending()
        }
    }

    private fun killPoint(name: String, stub: suspend (Throwable) -> Unit) = name to stub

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
        whenever(keychain.wipe(any())).thenThrow(CancellationException("Cancelled"))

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
    fun `a reset backs up a change of the paykit store first and leaves its backup in place`() = runTest {
        sut.invoke(resetWalletState = {}, onSuccess = {})

        val order = inOrder(backupRepo, paykitWalletService, keychain)
        order.verify(backupRepo).setWiping(true)
        order.verify(backupRepo).finishPaykitStoreBackup()
        order.verify(keychain).wipe(retainedKeys)
        order.verify(paykitWalletService).wipe()
        verify(paykitWalletService, never()).signOut()
    }

    @Test
    fun `a reset goes on when the last backup of the paykit store fails or takes too long`() = runTest {
        whenever { backupRepo.finishPaykitStoreBackup() }.thenReturn(Result.failure(IOException("offline")))
        assertTrue(sut.invoke(resetWalletState = {}, onSuccess = {}).isSuccess)

        whenever { backupRepo.finishPaykitStoreBackup() }.doSuspendableAnswer {
            delay(REMOTE_CALL_DURATION)
            Result.success(Unit)
        }
        assertTrue(sut.invoke(resetWalletState = {}, onSuccess = {}).isSuccess)
        assertTrue(testScheduler.currentTime <= 5_000, "waited '${testScheduler.currentTime}' ms")
        verify(backupRepo, times(2)).finishPaykitStoreBackup()
    }

    @Test
    fun `invoke should continue when endpoint cleanup fails`() = runTest {
        whenever { pubkyRepo.removeLegacyPaymentEndpoints() }.thenReturn(
            Result.failure(RuntimeException("Cleanup failed")),
        )

        val result = sut.invoke(
            resetWalletState = { onWipeCalled = true },
            onSuccess = { onSetWalletExistsStateCalled = true },
        )

        assertTrue(result.isSuccess)
        verify(pubkyRepo).wipeLocalState()
        verify(keychain).wipe(retainedKeys)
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
        verify(paykitWalletService, never()).wipe()
        verify(keychain, never()).wipe(any())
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
        inOrder.verify(keychain).wipe(retainedKeys)
    }

    @Test
    fun `migration cleanup failure keeps the wipe pending without erasing credentials`() = runTest {
        whenever { migrationService.cleanupAfterMigration() }.thenThrow(IllegalStateException("clear failed"))
        val result = sut.invoke(resetWalletState = {}, onSuccess = { onWipeCalled = true })
        assertTrue(result.isFailure)
        assertNotNull(profileRemovalStore.pendingAttempt())
        verify(migrationService).setNeedsPostMigrationSync(false)
        verify(migrationService, never()).markMigrationChecked()
        verify(keychain, never()).wipe(any())
        assertFalse(onWipeCalled)
    }

    @Test
    fun `migration flag refusal keeps the wipe pending without clearing migration data`() = runTest {
        whenever { migrationService.setNeedsPostMigrationSync(false) }.thenThrow(IllegalStateException("flag failed"))
        val result = sut.invoke(resetWalletState = {}, onSuccess = { onWipeCalled = true })
        assertTrue(result.isFailure)
        assertNotNull(profileRemovalStore.pendingAttempt())
        verify(migrationService, never()).cleanupAfterMigration()
        verify(migrationService, never()).markMigrationChecked()
        verify(keychain, never()).wipe(any())
        assertFalse(onWipeCalled)
    }

    @Test
    fun `database refusal retains the same attempt for confirmed local retry`() = runTest {
        whenever(db.clearAllTables()).thenThrow(IllegalStateException("DB clear failed"))
        val first = sut.invoke(resetWalletState = {}, onSuccess = { onWipeCalled = true })
        assertTrue(first.isFailure)
        val attempt = assertNotNull(profileRemovalStore.pendingAttempt())
        verify(keychain).wipe(retainedKeys)
        verify(settingsStore, never()).reset()
        assertFalse(onWipeCalled)
        doAnswer { Unit }.whenever(db).clearAllTables()
        clearInvocations(wakeRepo)
        val retry = sut.invoke(
            resetWalletState = {},
            onSuccess = { onWipeCalled = true },
            expectedPendingAttemptId = attempt,
        )
        assertTrue(retry.isSuccess)
        assertNull(profileRemovalStore.pendingAttempt())
        assertTrue(onWipeCalled)
        verify(wakeRepo, never()).unregister()
    }

    @Test
    fun `post-credential refusal survives durable restart and finishes only after a fresh local retry`() = test {
        val file = folder.newFile("wipe-restart.json").also { it.delete() }
        val owner = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val original = ProfileRemovalStore(DataStoreFactory.create(ProfileRemovalSerializer, scope = owner) { file })
        var credentialsPresent = true
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenAnswer { credentialsPresent }
        whenever { keychain.wipe(retainedKeys) }.doSuspendableAnswer { credentialsPresent = false }
        var refuseLocalMetadata = true
        whenever { pubkyRepo.wipeLocalState() }.doSuspendableAnswer {
            if (refuseLocalMetadata) throw IOException("profile persistence refused")
        }
        val first = createSut(removalStore = original).invoke(
            resetWalletState = { onWipeCalled = true },
            onSuccess = { onSetWalletExistsStateCalled = true },
        )
        assertIs<WipeIncomplete>(first.exceptionOrNull())
        val id = assertNotNull(original.pendingAttempt())
        assertFalse(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name))
        assertFalse(onWipeCalled)
        assertFalse(onSetWalletExistsStateCalled)
        requireNotNull(owner.coroutineContext[Job]).cancelAndJoin()

        val restarted = ProfileRemovalStore(
            DataStoreFactory.create(ProfileRemovalSerializer, scope = backgroundScope) { file }
        )
        val recoveredWipe = createSut(removalStore = restarted)
        assertEquals(WalletResetRecovery.Pending(id), restarted.walletResetRecovery.first())
        assertFailsWith<ProfileRemovalPending> { restarted.requireWalletAvailable() }
        clearInvocations(wakeRepo, keychain)
        // Restart/observation itself cannot replay cleanup or reconstruct absent credentials.
        verify(keychain, never()).wipe(any())
        val refusedRetry = recoveredWipe.invoke(
            resetWalletState = { onWipeCalled = true },
            onSuccess = { onSetWalletExistsStateCalled = true },
            expectedPendingAttemptId = id,
        )
        assertIs<WipeIncomplete>(refusedRetry.exceptionOrNull())
        assertEquals(id, restarted.pendingAttempt())
        assertFalse(onWipeCalled)
        assertFalse(onSetWalletExistsStateCalled)

        refuseLocalMetadata = false
        val completed = recoveredWipe.invoke(
            resetWalletState = { onWipeCalled = true },
            onSuccess = { onSetWalletExistsStateCalled = true },
            expectedPendingAttemptId = id,
        )
        assertTrue(completed.isSuccess)
        assertNull(restarted.pendingAttempt())
        restarted.requireWalletAvailable()
        assertEquals(WalletResetRecovery.Clear, restarted.walletResetRecovery.first())
        assertTrue(onWipeCalled)
        assertTrue(onSetWalletExistsStateCalled)
        verify(wakeRepo, never()).unregister()
    }

    @Test
    fun `final completion write refusal keeps the durable marker until a confirmed restart retry`() = test {
        val file = folder.newFile("wipe-completion.json").also { it.delete() }
        var refuseCompletion = true
        val serializer = object : Serializer<ProfileRemovalState> by ProfileRemovalSerializer {
            override suspend fun writeTo(t: ProfileRemovalState, output: OutputStream) {
                if (refuseCompletion && t.attemptId == null) throw IOException("completion write refused")
                ProfileRemovalSerializer.writeTo(t, output)
            }
        }
        val owner = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val original = ProfileRemovalStore(DataStoreFactory.create(serializer, scope = owner) { file })
        val result = createSut(removalStore = original).invoke(
            resetWalletState = { onWipeCalled = true },
            onSuccess = { onSetWalletExistsStateCalled = true },
        )
        assertIs<WipeIncomplete>(result.exceptionOrNull())
        verify(keychain).wipe(retainedKeys)
        verify(settingsStore).reset()
        verify(migrationService).markMigrationChecked()
        val id = assertNotNull(original.pendingAttempt())
        assertFalse(onWipeCalled)
        assertFalse(onSetWalletExistsStateCalled)
        requireNotNull(owner.coroutineContext[Job]).cancelAndJoin()

        val restarted = ProfileRemovalStore(DataStoreFactory.create(serializer, scope = backgroundScope) { file })
        assertEquals(WalletResetRecovery.Pending(id), restarted.walletResetRecovery.first())
        assertFailsWith<ProfileRemovalPending> { restarted.requireWalletAvailable() }
        clearInvocations(wakeRepo)
        refuseCompletion = false
        assertTrue(
            createSut(removalStore = restarted).invoke(
                resetWalletState = { onWipeCalled = true },
                onSuccess = { onSetWalletExistsStateCalled = true },
                expectedPendingAttemptId = id,
            ).isSuccess
        )
        assertNull(restarted.pendingAttempt())
        restarted.requireWalletAvailable()
        assertTrue(onWipeCalled)
        assertTrue(onSetWalletExistsStateCalled)
        verify(wakeRepo, never()).unregister()
    }

    @Test
    fun `confirmed stale reset attempt cannot erase the current wallet`() = runTest {
        val current = UUID.randomUUID().toString()
        profileRemovalStore.withAccess(current, ProfileRemovalScope.WALLET_WIPE) { profileRemovalStore.begin(current) }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val active = async {
            connectionRecovery.withCurrentWallet {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        val result = sut.invoke(
            resetWalletState = {},
            onSuccess = {},
            expectedPendingAttemptId = UUID.randomUUID().toString(),
        )
        assertTrue(active.isActive)
        release.complete(Unit)
        active.await()
        verify(backupRepo, never()).setWiping(any())
        verify(lightningRepo, never()).setWiping(any())
        assertTrue(result.isFailure)
        assertEquals(current, profileRemovalStore.pendingAttempt())
        verify(lightningRepo, never()).stop()
        verify(keychain, never()).wipe(any())
        verify(coreService, never()).wipeData()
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
        inOrder.verify(keychain).wipe(retainedKeys)
        verify(backupRepo).setWiping(false)
    }

    @Test
    fun `profile-only removal cannot be resumed as a wallet reset`() = runTest {
        val current = UUID.randomUUID().toString()
        profileRemovalStore.withAccess(current) { profileRemovalStore.begin(current) }
        val result = sut.invoke(resetWalletState = {}, onSuccess = {}, expectedPendingAttemptId = current)
        assertTrue(result.isFailure)
        verify(keychain, never()).wipe(any())
        assertEquals(current, profileRemovalStore.pendingAttempt())
    }
}
