package to.bitkit.services.paykit

import dagger.Lazy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.data.SettingsStore
import to.bitkit.models.NodeLifecycleState
import to.bitkit.repositories.ConnectivityRepo
import to.bitkit.repositories.ConnectivityState
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.repositories.RingSignInRepo
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitWalletStarterTest : BaseUnitTest() {
    private val nodeState = MutableStateFlow(LightningState())
    private val pubkySignIn = MutableStateFlow<PubkySignIn?>(null)
    private val online = MutableStateFlow(ConnectivityState.CONNECTED)
    private val paykitWalletService = mock<PaykitWalletService>()
    private val lightningRepo = mock<LightningRepo> { on { lightningState } doReturn nodeState }
    private val pubkyRepo = mock<PubkyRepo> { on { signIn } doReturn pubkySignIn }
    private val connectivityRepo = mock<ConnectivityRepo> { on { isOnline } doReturn online }
    private val isPaykitSwitchOn = MutableStateFlow(true)
    private val settingsStore = mock<SettingsStore> { on { isPaykitSwitchOn } doReturn isPaykitSwitchOn }
    private val signerIdMerges = MutableStateFlow(0)
    private val backedUpRecords = mock<PaykitBackedUpRecords> { on { signerIdMerges } doReturn signerIdMerges }
    private val ringSignInRepo = mock<RingSignInRepo>()
    private val sut =
        PaykitWalletStarter(
            { lightningRepo },
            { pubkyRepo },
            { connectivityRepo },
            { paykitWalletService },
            { settingsStore },
            { backedUpRecords },
            { ringSignInRepo },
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
            lazy("settings", settingsStore),
            lazy("records", backedUpRecords),
            lazy("ring", ringSignInRepo),
            StandardTestDispatcher(testScheduler),
        )

        starter.start()
        assertTrue(resolved.isEmpty())

        runCurrent()
        assertEquals(setOf("lightning", "pubky", "wallet", "settings", "ring"), resolved.toSet())
        verify(ringSignInRepo).resume()

        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        runCurrent()
        assertTrue("connectivity" in resolved)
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
    fun `turning Paykit off closes the wallet of the signed-in user and turning it on opens it again`() = test {
        started()
        nodeState.value = nodeState.value.copy(nodeLifecycleState = NodeLifecycleState.Running)
        pubkySignIn.value = PubkySignIn("pubky-key", 1)
        advanceUntilIdle()

        isPaykitSwitchOn.value = false
        advanceUntilIdle()
        verifyBlocking(paykitWalletService) { shutdown() }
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
    }

    @Test
    fun `paykit wallet open retries are bounded and stop once the wallet is open`() = test {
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
        verifyBlocking(paykitWalletService, times(6)) { start() }

        whenever(paykitWalletService.nativeWallet).thenReturn(mock())
        pubkySignIn.value = PubkySignIn("pubky-key", 2)
        advanceUntilIdle()
        online.value = ConnectivityState.DISCONNECTED
        advanceUntilIdle()
        online.value = ConnectivityState.CONNECTED
        advanceUntilIdle()
        verifyBlocking(paykitWalletService, times(7)) { start() }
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
