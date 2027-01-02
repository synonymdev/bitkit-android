package to.bitkit.services.paykit

import dagger.Lazy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.data.SettingsStore
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.models.NodeLifecycleState
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.ConnectivityRepo
import to.bitkit.repositories.ConnectivityState
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.PaykitAppsRepo
import to.bitkit.repositories.PrivatePaykitAddressReservationRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.repositories.RingSignInRepo
import to.bitkit.security.WipeCoordinator
import to.bitkit.security.WipeState
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.memoryKeychain
import to.bitkit.usecases.WipeStep
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitWalletStarterTest : BaseUnitTest() {
    private val nodeState = MutableStateFlow(LightningState())
    private val pubkySignIn = MutableStateFlow<PubkySignIn?>(null)
    private val online = MutableStateFlow(ConnectivityState.CONNECTED)
    private val mayOpenLater = MutableStateFlow(false)
    private val paykitWalletService = mock<PaykitWalletService> { on { mayOpenLater } doReturn mayOpenLater }
    private val appsRepo = mock<PaykitAppsRepo>()
    private val recoveryMode = MutableStateFlow(false)
    private val monitoredTypes = MutableStateFlow(0L)
    private val lightningRepo = mock<LightningRepo> {
        on { lightningState } doReturn nodeState
        on { isRecoveryMode } doReturn recoveryMode
        on { monitoredTypesVersion } doReturn monitoredTypes
    }
    private val addressReservationRepo = mock<PrivatePaykitAddressReservationRepo>()
    private val awaitsSession = MutableStateFlow(false)
    private val pubkyRepo = mock<PubkyRepo> {
        on { signIn } doReturn pubkySignIn
        on { awaitsSession } doReturn awaitsSession
    }
    private val connectivityRepo = mock<ConnectivityRepo> { on { isOnline } doReturn online }
    private val ringSignInRepo = mock<RingSignInRepo>()
    private val wipe = MutableStateFlow<WipeState>(WipeState.Idle)
    private val wipeCoordinator = mock<WipeCoordinator> { on { state } doReturn wipe }
    private val isPaykitSwitchOn = MutableStateFlow(true)
    private val settingsStore = mock<SettingsStore> { on { isPaykitSwitchOn } doReturn isPaykitSwitchOn }
    private val backupRepo = mock<BackupRepo> {
        onBlocking { finishPaykitStoreBackup() } doReturn Result.success(Unit)
    }
    private val walletBackupStore = PaykitWalletBackupStore(memoryKeychain(), Json)
    private val signerIdMerges = MutableStateFlow(0)
    private val backedUpRecords = mock<PaykitBackedUpRecords> { on { signerIdMerges } doReturn signerIdMerges }
    private val sut =
        PaykitWalletStarter(
            { lightningRepo },
            { pubkyRepo },
            { connectivityRepo },
            { paykitWalletService },
            { addressReservationRepo },
            { ringSignInRepo },
            { appsRepo },
            { wipeCoordinator },
            { settingsStore },
            { backedUpRecords },
            { backupRepo },
            { walletBackupStore },
            testDispatcher,
        )

    // With no Activity or ViewModel: the observer runs on its own scope, as on the app's.
    private fun TestScope.started() = sut.start(backgroundScope)

    @Test
    fun `starting resolves nothing on the caller and connectivity only once the node runs with a sign-in`() = test {
        val resolved = mutableListOf<String>()
        fun <T : Any> lazy(name: String, value: T) = Lazy {
            resolved += name
            value
        }
        val starter = PaykitWalletStarter(
            lazy("lightning", lightningRepo),
            lazy("pubky", pubkyRepo),
            lazy("connectivity", connectivityRepo),
            lazy("wallet", paykitWalletService),
            lazy("reservations", addressReservationRepo),
            lazy("ring", ringSignInRepo),
            lazy("apps", appsRepo),
            lazy("wipe", wipeCoordinator),
            lazy("settings", settingsStore),
            lazy("records", backedUpRecords),
            lazy("backup", backupRepo),
            lazy("changes", walletBackupStore),
            StandardTestDispatcher(testScheduler),
        )

        starter.start()
        assertTrue(resolved.isEmpty())

        runCurrent()
        assertEquals(setOf("lightning", "pubky", "wallet", "ring", "wipe", "settings", "changes"), resolved.toSet())
        verify(ringSignInRepo).resume()

        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        runCurrent()
        assertTrue("connectivity" in resolved)
    }

    @Test
    fun `each change of the records marks the wallet backup, also without a node, a sign-in or a screen`() = test {
        // Before the starter runs, too.
        walletBackupStore.onRecordsChanged()
        started()
        advanceUntilIdle()
        verifyBlocking(backupRepo, times(1)) { markPaykitRecordsChanged() }

        walletBackupStore.onRecordsChanged()
        advanceUntilIdle()
        verifyBlocking(backupRepo, times(2)) { markPaykitRecordsChanged() }
    }

    @Test
    fun `each node start and each change of watched types reveals the reserved addresses, also signed out`() = test {
        started()
        advanceUntilIdle()
        verifyBlocking(addressReservationRepo, never()) { reconcileReservedIndexesWithLdk() }

        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        advanceUntilIdle()
        verifyBlocking(addressReservationRepo, times(1)) { reconcileReservedIndexesWithLdk() }

        monitoredTypes.value++
        advanceUntilIdle()
        verifyBlocking(addressReservationRepo, times(2)) { reconcileReservedIndexesWithLdk() }

        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Stopped)
        advanceUntilIdle()
        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        advanceUntilIdle()
        verifyBlocking(addressReservationRepo, times(3)) { reconcileReservedIndexesWithLdk() }
    }

    @Test
    fun `the paykit wallet starts when the session becomes active while the node runs`() = test {
        started()
        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        advanceUntilIdle()
        verifyBlocking(paykitWalletService, never()) { start() }

        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceUntilIdle()

        verifyBlocking(paykitWalletService) { start() }
    }

    @Test
    fun `at launch the paykit wallet starts before the session is back, and the sign-in goes on with that start`() =
        test {
            awaitsSession.value = true
            val firstStart = Job()
            whenever(paykitWalletService.launchStart()).thenReturn(firstStart)
            started()
            sut.onForeground()
            advanceUntilIdle()
            verify(paykitWalletService).launchStart()
            verify(paykitWalletService).allowSignerRestore()
            verifyBlocking(paykitWalletService, never()) { start() }
            verifyBlocking(appsRepo, never()) { resume() }
            verifyBlocking(appsRepo, never()) { followPendingApprovals() }

            pubkySignIn.value = PubkySignIn("pubky-key", 1)
            awaitsSession.value = false
            advanceUntilIdle()
            assertTrue(firstStart.isActive)
            verifyBlocking(paykitWalletService, never()) { start() }

            firstStart.complete()
            advanceUntilIdle()
            verifyBlocking(paykitWalletService) { start() }
            verifyBlocking(appsRepo) { resume() }
            verifyBlocking(appsRepo) { followPendingApprovals() }
            verifyBlocking(paykitWalletService, never()) { shutdown() }
            verifyBlocking(paykitWalletService, never()) { close() }
        }

    @Test
    fun `a wallet opened for a session that can't be restored shuts down and takes nothing back`() = test {
        awaitsSession.value = true
        whenever(paykitWalletService.launchStart()).thenReturn(Job().apply { complete() })
        started()
        sut.onForeground()
        advanceUntilIdle()

        awaitsSession.value = false
        advanceUntilIdle()

        verifyBlocking(paykitWalletService) { shutdown() }
        verifyBlocking(paykitWalletService, never()) { close() }
        verifyBlocking(backupRepo, never()) { finishPaykitStoreBackup() }
    }

    @Test
    fun `turning Paykit off while the session is awaited takes back what the open wallet shares`() = test {
        awaitsSession.value = true
        whenever(paykitWalletService.launchStart()).thenReturn(Job().apply { complete() })
        started()
        sut.onForeground()
        advanceUntilIdle()

        isPaykitSwitchOn.value = false
        advanceUntilIdle()

        verifyBlocking(paykitWalletService) { close() }
    }

    @Test
    fun `an open wallet whose session is still to be checked starts again when the network returns`() = test {
        whenever(paykitWalletService.nativeWallet).thenReturn(mock())
        whenever(paykitWalletService.awaitsSessionCheck).thenReturn(true)
        started()
        sut.onForeground()
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceUntilIdle()
        verifyBlocking(paykitWalletService) { start() }

        online.value = ConnectivityState.DISCONNECTED
        advanceUntilIdle()
        online.value = ConnectivityState.CONNECTED
        advanceUntilIdle()
        verifyBlocking(paykitWalletService, times(2)) { start() }

        whenever(paykitWalletService.awaitsSessionCheck).thenReturn(false)
        sut.onForeground()
        advanceUntilIdle()
        verifyBlocking(paykitWalletService, times(2)) { start() }
    }

    @Test
    fun `an open wallet whose session can't be checked starts again by itself on screen until it is`() = test {
        whenever(paykitWalletService.nativeWallet).thenReturn(mock())
        whenever(paykitWalletService.awaitsSessionCheck).thenReturn(true)
        mayOpenLater.value = true
        started()
        sut.onForeground()
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        runCurrent()
        verifyBlocking(paykitWalletService) { start() }

        advanceTimeBy(2.seconds)
        verifyBlocking(paykitWalletService, times(2)) { start() }

        whenever(paykitWalletService.awaitsSessionCheck).thenReturn(false)
        advanceTimeBy(1.minutes)
        verifyBlocking(paykitWalletService, times(2)) { start() }
    }

    @Test
    fun `turning Paykit off closes the wallet of the signed-in user and turning it on opens it again`() = test {
        started()
        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceUntilIdle()

        isPaykitSwitchOn.value = false
        advanceUntilIdle()
        verifyBlocking(paykitWalletService) { close() }
        verifyBlocking(paykitWalletService, never()) { shutdown() }
        sut.onForeground()
        advanceUntilIdle()
        verifyBlocking(paykitWalletService) { start() }

        isPaykitSwitchOn.value = true
        advanceUntilIdle()
        verifyBlocking(paykitWalletService, times(2)) { start() }
    }

    @Test
    fun `the paykit wallet starts again for a new sign-in of the same key and after a node restart`() = test {
        started()
        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceUntilIdle()

        // Signed out and in again faster than the flow delivers the sign-out.
        pubkySignIn.value = PubkySignIn("pubky-key", 3)
        advanceUntilIdle()
        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Stopped)
        advanceUntilIdle()
        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        advanceUntilIdle()

        verifyBlocking(paykitWalletService, times(3)) { start() }
    }

    @Test
    fun `the paykit wallet shuts down when the node stops and starts again when it runs`() = test {
        started()
        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceUntilIdle()

        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Stopped)
        advanceUntilIdle()
        verifyBlocking(paykitWalletService) { shutdown() }
        // A node stop leaves the public endpoints up.
        verifyBlocking(paykitWalletService, never()) { close() }

        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        advanceUntilIdle()
        verifyBlocking(paykitWalletService, times(2)) { start() }
        verifyBlocking(paykitWalletService, times(1)) { shutdown() }
    }

    @Test
    fun `pending approvals are followed only while the wallet can be open`() = test {
        val followed = mutableListOf<String>()
        whenever { appsRepo.followPendingApprovals() }.doSuspendableAnswer {
            followed += "followed"
            try {
                awaitCancellation()
            } finally {
                followed += "ended"
            }
        }
        started()
        advanceUntilIdle()
        assertTrue(followed.isEmpty())

        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceUntilIdle()
        assertEquals(listOf("followed"), followed)

        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Stopped)
        advanceUntilIdle()
        assertEquals(listOf("followed", "ended"), followed)
    }

    @Test
    fun `on screen the paykit wallet opens before the node runs, and stays open while the node starts and stops`() =
        test {
            started()
            sut.onForeground()
            pubkySignIn.value = PubkySignIn("pubky-key", 1)
            advanceUntilIdle()
            verifyBlocking(paykitWalletService) { start() }
            verify(paykitWalletService).allowSignerRestore()
            verify(paykitWalletService).isInUse = true
            whenever(paykitWalletService.nativeWallet).thenReturn(mock())

            nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
            advanceUntilIdle()
            nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Stopped)
            advanceUntilIdle()

            verifyBlocking(paykitWalletService, times(1)) { start() }
            verifyBlocking(paykitWalletService, never()) { shutdown() }
        }

    @Test
    fun `each leave of the app is counted, which a launch is not`() = test {
        started()
        advanceUntilIdle()
        verify(paykitWalletService, never()).timesAppWasLeft = 1

        sut.onForeground()
        advanceUntilIdle()
        sut.onBackground()
        advanceUntilIdle()

        verify(paykitWalletService).timesAppWasLeft = 1
        verify(paykitWalletService, atLeastOnce()).isInUse = false
    }

    @Test
    fun `the paykit wallet shuts down off screen only once the node is off too`() = test {
        started()
        sut.onForeground()
        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceUntilIdle()
        whenever(paykitWalletService.nativeWallet).thenReturn(mock())

        sut.onBackground()
        advanceUntilIdle()
        verifyBlocking(paykitWalletService, never()) { shutdown() }

        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Stopped)
        advanceUntilIdle()
        verifyBlocking(paykitWalletService) { shutdown() }

        sut.onForeground()
        advanceUntilIdle()
        verifyBlocking(paykitWalletService, times(2)) { start() }
    }

    @Test
    fun `in recovery the paykit wallet stays closed on screen`() = test {
        recoveryMode.value = true
        started()
        sut.onForeground()
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceUntilIdle()

        verifyBlocking(paykitWalletService, never()) { start() }
    }

    @Test
    fun `behind the wipe gate the paykit wallet closes and stays closed until the gate is down`() = test {
        started()
        sut.onForeground()
        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceUntilIdle()
        verifyBlocking(paykitWalletService) { start() }

        wipe.value = WipeState.Running
        advanceUntilIdle()
        // The wipe takes the payment lists back, so it must not find the wallet only shut down.
        verifyBlocking(paykitWalletService) { close(isForWipe = true) }
        verifyBlocking(paykitWalletService, never()) { shutdown() }
        clearInvocations(paykitWalletService)

        // A wipe that failed keeps the gate up, on screen and with the node stopped or still running.
        wipe.value = WipeState.Failed(WipeStep.LDK_STORAGE, AppError("locked"))
        advanceUntilIdle()
        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Stopped)
        sut.onForeground()
        advanceUntilIdle()
        verifyBlocking(paykitWalletService, never()) { start() }
        verifyBlocking(paykitWalletService, never()) { onWipeGateDown() }

        wipe.value = WipeState.Idle
        advanceUntilIdle()
        verifyBlocking(paykitWalletService) { start() }
        verifyBlocking(paykitWalletService) { onWipeGateDown() }
    }

    @Test
    fun `a wipe has the open store backed up before the paykit wallet closes`() = test {
        started()
        sut.onForeground()
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceUntilIdle()
        verifyBlocking(backupRepo, never()) { finishPaykitStoreBackup() }

        wipe.value = WipeState.Running
        advanceUntilIdle()

        inOrder(backupRepo, paykitWalletService) {
            verifyBlocking(backupRepo) { finishPaykitStoreBackup() }
            verifyBlocking(paykitWalletService) { close(isForWipe = true) }
        }
    }

    @Test
    fun `a wipe's last backup that never ends keeps the paykit wallet open for seconds only`() = test {
        whenever(backupRepo.finishPaykitStoreBackup()).doSuspendableAnswer { awaitCancellation() }
        started()
        sut.onForeground()
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceUntilIdle()

        wipe.value = WipeState.Running
        runCurrent()
        advanceTimeBy(5.seconds)
        verifyBlocking(paykitWalletService, never()) { close(any()) }

        runCurrent()
        verifyBlocking(paykitWalletService) { close(isForWipe = true) }
    }

    @Test
    fun `turning Paykit off has the open store backed up before the paykit wallet closes`() = test {
        val backup = CompletableDeferred<Result<Unit>>()
        whenever(backupRepo.finishPaykitStoreBackup()).doSuspendableAnswer { backup.await() }
        started()
        sut.onForeground()
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceUntilIdle()
        clearInvocations(paykitWalletService)

        isPaykitSwitchOn.value = false
        runCurrent()
        verifyBlocking(backupRepo) { finishPaykitStoreBackup() }
        verify(paykitWalletService).isInUse = false
        verifyBlocking(paykitWalletService, never()) { close() }

        backup.complete(Result.success(Unit))
        runCurrent()
        verifyBlocking(paykitWalletService) { close() }
    }

    @Test
    fun `turning Paykit off closes the paykit wallet at once when its last backup fails`() = test {
        whenever(backupRepo.finishPaykitStoreBackup()).thenReturn(Result.failure(AppError("offline")))
        started()
        sut.onForeground()
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceUntilIdle()

        isPaykitSwitchOn.value = false
        runCurrent()

        verifyBlocking(backupRepo) { finishPaykitStoreBackup() }
        verifyBlocking(paykitWalletService) { close() }
    }

    @Test
    fun `turning Paykit off keeps the paykit wallet open for seconds only for a last backup that never ends`() = test {
        whenever(backupRepo.finishPaykitStoreBackup()).doSuspendableAnswer { awaitCancellation() }
        started()
        sut.onForeground()
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceUntilIdle()

        isPaykitSwitchOn.value = false
        runCurrent()
        advanceTimeBy(5.seconds)
        verifyBlocking(backupRepo) { finishPaykitStoreBackup() }
        verifyBlocking(paykitWalletService, never()) { close() }

        runCurrent()
        verifyBlocking(paykitWalletService) { close() }
    }

    @Test
    fun `a sign-out closes the paykit wallet without another last backup`() = test {
        started()
        sut.onForeground()
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceUntilIdle()

        pubkySignIn.value = null
        advanceUntilIdle()

        verifyBlocking(paykitWalletService) { close() }
        verifyBlocking(backupRepo, never()) { finishPaykitStoreBackup() }
    }

    @Test
    fun `leaving the app before a sign-in is seen here still closes the paykit wallet`() = test {
        started()
        sut.onForeground()
        advanceUntilIdle()
        verifyBlocking(paykitWalletService, never()) { close() }

        // The sign-in's own start may have read the app as on screen.
        sut.onBackground()
        advanceUntilIdle()
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceUntilIdle()

        verifyBlocking(paykitWalletService, never()) { start() }
        verifyBlocking(paykitWalletService) { close() }
    }

    @Test
    fun `a paykit wallet open that failed while the node started is retried`() = test {
        started()
        whenever(paykitWalletService.start()).doSuspendableAnswer {
            nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
            false
        }
        sut.onForeground()
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceUntilIdle()

        verifyBlocking(paykitWalletService, times(2)) { start() }
    }

    @Test
    fun `a failed paykit wallet open is retried when the node starts`() = test {
        started()
        sut.onForeground()
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceUntilIdle()

        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        advanceUntilIdle()

        verifyBlocking(paykitWalletService, times(2)) { start() }
    }

    @Test
    fun `the paykit wallet closes as signed out when the sign-in ends, also together with the node`() = test {
        // Queued, so the starter sees both changes only once both are made.
        sut.start(backgroundScope + StandardTestDispatcher(testScheduler))
        for (isNodeStopping in listOf(false, true)) {
            nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
            pubkySignIn.value = PubkySignIn("pubky-key", 1)
            runCurrent()
            clearInvocations(paykitWalletService)

            if (isNodeStopping) {
                nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Stopped)
            }
            pubkySignIn.value = null
            runCurrent()

            verifyBlocking(paykitWalletService) { close() }
            verifyBlocking(paykitWalletService, never()) { shutdown() }
        }
    }

    @Test
    fun `the paykit wallet stays open until a profile deletion ended, as its app leaves with it open`() = test {
        val deletion = CompletableDeferred<Unit>()
        whenever(pubkyRepo.awaitProfileDeletion()).doSuspendableAnswer { deletion.await() }
        started()
        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceUntilIdle()

        pubkySignIn.value = null
        advanceUntilIdle()
        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Stopped)
        advanceUntilIdle()
        verifyBlocking(paykitWalletService, never()) { close() }
        verifyBlocking(paykitWalletService, never()) { shutdown() }

        deletion.complete(Unit)
        advanceUntilIdle()
        verifyBlocking(paykitWalletService) { close() }
    }

    @Test
    fun `a paykit wallet that goes out of use while a profile is still being deleted closes after that`() = test {
        for (isDeleted in listOf(false, true)) {
            val deletion = CompletableDeferred<Unit>()
            whenever(pubkyRepo.awaitProfileDeletion()).doSuspendableAnswer { deletion.await() }
            if (!isDeleted) started()
            nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
            pubkySignIn.value = PubkySignIn("pubky-key", 1)
            advanceUntilIdle()
            clearInvocations(paykitWalletService)

            nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Stopped)
            advanceUntilIdle()
            verifyBlocking(paykitWalletService, never()) { close() }
            verifyBlocking(paykitWalletService, never()) { shutdown() }

            if (isDeleted) pubkySignIn.value = null
            deletion.complete(Unit)
            advanceUntilIdle()
            verifyBlocking(paykitWalletService, times(if (isDeleted) 1 else 0)) { close() }
            verifyBlocking(paykitWalletService, times(if (isDeleted) 0 else 1)) { shutdown() }
        }
    }

    @Test
    fun `a failed paykit wallet open is retried when the network returns or the app comes back`() = test {
        started()
        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceUntilIdle()

        online.value = ConnectivityState.DISCONNECTED
        advanceUntilIdle()
        online.value = ConnectivityState.CONNECTED
        advanceUntilIdle()
        verifyBlocking(paykitWalletService, times(2)) { start() }

        verify(paykitWalletService, never()).allowSignerRestore()

        sut.onForeground()
        advanceUntilIdle()
        verifyBlocking(paykitWalletService, times(3)) { start() }
        verify(paykitWalletService).allowSignerRestore()

        sut.onForeground()
        advanceUntilIdle()
        verifyBlocking(paykitWalletService, times(4)) { start() }
        // Coming back to the app takes no signing from the device that signs now; only its launch may restore it.
        verify(paykitWalletService).allowSignerRestore()
        verify(paykitWalletService, times(3)).onReturn()
    }

    @Test
    fun `an open paykit wallet hears each time the app comes back or the network returns`() = test {
        started()
        whenever(paykitWalletService.nativeWallet).thenReturn(mock())
        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceUntilIdle()
        verify(paykitWalletService, never()).onReturn()

        sut.onForeground()
        advanceUntilIdle()
        verify(paykitWalletService, times(1)).onReturn()
        verify(ringSignInRepo, times(1)).onForeground()

        online.value = ConnectivityState.DISCONNECTED
        advanceUntilIdle()
        online.value = ConnectivityState.CONNECTED
        advanceUntilIdle()
        verify(paykitWalletService, times(2)).onReturn()
        verifyBlocking(paykitWalletService, times(1)) { start() }
    }

    @Test
    fun `a failed paykit wallet open is retried each time the network returns, until the wallet is open`() = test {
        started()
        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceUntilIdle()

        repeat(8) {
            online.value = ConnectivityState.DISCONNECTED
            advanceUntilIdle()
            online.value = ConnectivityState.CONNECTED
            advanceUntilIdle()
        }
        verifyBlocking(paykitWalletService, times(9)) { start() }

        whenever(paykitWalletService.nativeWallet).thenReturn(mock())
        pubkySignIn.value = PubkySignIn("pubky-key", 2)
        advanceUntilIdle()
        online.value = ConnectivityState.DISCONNECTED
        advanceUntilIdle()
        online.value = ConnectivityState.CONNECTED
        advanceUntilIdle()
        verifyBlocking(paykitWalletService, times(10)) { start() }
    }

    @Test
    fun `on screen a failed paykit wallet open is retried by itself after longer and longer pauses`() = test {
        mayOpenLater.value = true
        started()
        sut.onForeground()
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        verifyBlocking(paykitWalletService) { start() }

        val pauses = listOf(1, 2, 4, 8, 16, 30, 30)
        pauses.forEachIndexed { index, pause ->
            advanceTimeBy(pause.seconds)
            verifyBlocking(paykitWalletService, times(index + 1)) { start() }
            runCurrent()
            verifyBlocking(paykitWalletService, times(index + 2)) { start() }
        }

        whenever(paykitWalletService.nativeWallet).thenReturn(mock())
        advanceTimeBy(5.minutes)
        verifyBlocking(paykitWalletService, times(pauses.size + 1)) { start() }
    }

    @Test
    fun `a paykit wallet open that was refused is retried only when something changes`() = test {
        started()
        sut.onForeground()
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceTimeBy(5.minutes)
        verifyBlocking(paykitWalletService) { start() }

        sut.onForeground()
        advanceTimeBy(5.minutes)
        verifyBlocking(paykitWalletService, times(2)) { start() }
    }

    @Test
    fun `on screen a paykit wallet that a start elsewhere left closed is opened again by itself`() = test {
        whenever(paykitWalletService.nativeWallet).thenReturn(mock())
        started()
        sut.onForeground()
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceTimeBy(5.minutes)
        verifyBlocking(paykitWalletService) { start() }

        // As after a restore, whose own start reached nothing.
        whenever(paykitWalletService.nativeWallet).thenReturn(null)
        mayOpenLater.value = true
        runCurrent()
        verifyBlocking(paykitWalletService) { start() }
        advanceTimeBy(2.seconds)
        verifyBlocking(paykitWalletService, times(2)) { start() }

        // That one opened it, and much later another one elsewhere fails.
        whenever(paykitWalletService.nativeWallet).thenReturn(mock())
        mayOpenLater.value = false
        advanceTimeBy(5.minutes)
        verifyBlocking(paykitWalletService, times(2)) { start() }
        whenever(paykitWalletService.nativeWallet).thenReturn(null)
        mayOpenLater.value = true
        advanceTimeBy(2.seconds)
        verifyBlocking(paykitWalletService, times(3)) { start() }
    }

    @Test
    fun `a failed paykit wallet open is retried by itself only while the app is on screen`() = test {
        mayOpenLater.value = true
        started()
        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceTimeBy(5.minutes)
        verifyBlocking(paykitWalletService) { start() }

        sut.onForeground()
        verifyBlocking(paykitWalletService, times(2)) { start() }
        advanceTimeBy(10.seconds)
        verifyBlocking(paykitWalletService, times(5)) { start() }

        sut.onBackground()
        advanceTimeBy(5.minutes)
        verifyBlocking(paykitWalletService, times(5)) { start() }

        // A return tries at once, and then after a short pause again.
        sut.onForeground()
        advanceTimeBy(2.seconds)
        verifyBlocking(paykitWalletService, times(7)) { start() }
    }

    @Test
    fun `approvals and disconnects resume once the wallet has started and, if due, when the app comes back`() = test {
        started()
        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        advanceUntilIdle()
        verify(appsRepo, never()).resume()

        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceUntilIdle()
        inOrder(paykitWalletService, appsRepo) {
            verifyBlocking(paykitWalletService) { start() }
            verify(appsRepo).resume()
        }

        whenever(paykitWalletService.nativeWallet).thenReturn(mock())
        sut.onForeground()
        advanceUntilIdle()
        verify(appsRepo, times(1)).resume()
        verify(appsRepo).resumeIfDue()
        verifyBlocking(paykitWalletService, times(1)) { start() }
    }

    @Test
    fun `what is still due of the approvals and disconnects goes on once the app is back online`() = test {
        started()
        whenever(paykitWalletService.nativeWallet).thenReturn(mock())
        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceUntilIdle()

        online.value = ConnectivityState.DISCONNECTED
        advanceUntilIdle()
        verify(appsRepo, never()).resumeIfDue()
        online.value = ConnectivityState.CONNECTED
        advanceUntilIdle()

        verify(appsRepo).resumeIfDue()
        verify(appsRepo, times(1)).resume()
    }

    @Test
    fun `nothing that is still due goes on back online while the session is awaited`() = test {
        awaitsSession.value = true
        whenever(paykitWalletService.launchStart()).thenReturn(Job().apply { complete() })
        started()
        sut.onForeground()
        advanceUntilIdle()
        // The return to the app itself asks for what is due.
        clearInvocations(appsRepo)

        online.value = ConnectivityState.DISCONNECTED
        advanceUntilIdle()
        online.value = ConnectivityState.CONNECTED
        advanceUntilIdle()

        verify(paykitWalletService, times(2)).onReturn()
        verify(appsRepo, never()).resumeIfDue()
        verify(appsRepo, never()).resume()
    }

    @Test
    fun `a wallet that did not open opens once another phone's backup brought a signer ID`() = test {
        started()
        signerIdMerges.value = 1
        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceUntilIdle()
        verifyBlocking(paykitWalletService) { start() }

        signerIdMerges.value = 2
        advanceUntilIdle()
        verifyBlocking(paykitWalletService, times(2)) { start() }

        // The backup is merged while the open still runs, too late for it.
        whenever(paykitWalletService.start()).doSuspendableAnswer {
            signerIdMerges.compareAndSet(2, 3)
            false
        }
        pubkySignIn.value = PubkySignIn("pubky-key", 2)
        advanceUntilIdle()
        verifyBlocking(paykitWalletService, times(4)) { start() }

        whenever(paykitWalletService.nativeWallet).thenReturn(mock())
        signerIdMerges.value = 4
        advanceUntilIdle()
        verifyBlocking(paykitWalletService, times(4)) { start() }
    }

    @Test
    fun `a node stop cancels a paykit wallet start still under way`() = test {
        started()
        var startsCancelled = 0
        whenever(paykitWalletService.start()).doSuspendableAnswer {
            try {
                awaitCancellation()
            } catch (e: CancellationException) {
                startsCancelled++
                throw e
            }
        }
        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        runCurrent()

        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Stopped)
        runCurrent()

        assertEquals(1, startsCancelled)
        verifyBlocking(paykitWalletService, times(1)) { start() }
    }
}
