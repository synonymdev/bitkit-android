package to.bitkit.repositories

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.WalletGate
import to.bitkit.data.keychain.Keychain
import to.bitkit.onchain.OnchainWalletStarter
import to.bitkit.services.AppForeground
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.connectionRecoveryFixture
import to.bitkit.test.openWalletGate
import javax.inject.Provider
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalCoroutinesApi::class)
class WalletStartTest : BaseUnitTest() {
    private val gate = openWalletGate()
    private val foreground = AppForeground().apply { set(true) }
    private val isOnline = MutableStateFlow(ConnectivityState.CONNECTED)
    private val connectivityRepo = mock<ConnectivityRepo> { on { isOnline } doReturn isOnline }
    private val settingsStore = mock<SettingsStore> { on { data } doReturn flowOf(SettingsData()) }
    private val recovery = connectionRecoveryFixture(settingsStore)
    private val starter = mock<OnchainWalletStarter>()
    private val walletState = MutableStateFlow(WalletState(walletExists = true))
    private val walletRepo = mock<WalletRepo> { on { walletState } doReturn walletState }
    private val lightningRepo = mock<LightningRepo>()
    private val swaps = mock<PubkySwapsRouteRepo>()
    private var connectSpark: suspend () -> Result<Unit> = { Result.success(Unit) }
    private var openSavings: suspend () -> Unit = {}
    private val sparkRepo = mock<SparkRepo>()

    private val sut = WalletStart(
        bgDispatcher = testDispatcher,
        walletGate = gate,
        appForeground = foreground,
        connectivityRepo = connectivityRepo,
        connectionRecovery = recovery,
        onchainStarter = starter,
        walletRepo = Provider { walletRepo },
        lightningRepo = Provider { lightningRepo },
        sparkRepo = Provider { sparkRepo },
        pubkySwapsRouteRepo = Provider { swaps },
    )

    @Before
    fun setUp() {
        whenever { sparkRepo.start(any(), any()) }.doSuspendableAnswer { connectSpark() }
        whenever { starter.ensureOpen(any()) }.doSuspendableAnswer { openSavings() }
        whenever { walletRepo.refreshBip21IfShown() }.thenReturn(Result.success(Unit))
    }

    private fun TestScope.leaveAndReturn() {
        foreground.set(false)
        runCurrent()
        foreground.set(true)
        runCurrent()
    }

    private suspend fun verifyStarts(count: Int) {
        verify(starter, times(count)).ensureOpen(0)
        verify(sparkRepo, times(count)).start(0)
    }

    @Test
    fun `savings and spark start once for a wallet on screen`() = test {
        walletState.value = WalletState(walletExists = false)
        foreground.set(false)
        sut.begin()
        sut.begin()
        advanceUntilIdle()
        verifyStarts(0)

        foreground.set(true)
        advanceUntilIdle()
        verifyStarts(0)

        walletState.value = WalletState(walletExists = true)
        advanceUntilIdle()
        verifyStarts(1)

        walletState.value = WalletState(walletExists = true, onchainAddress = "address")
        advanceUntilIdle()
        verifyStarts(1)
    }

    @Test
    fun `neither side waits for the other`() = test {
        openSavings = { awaitCancellation() }
        sut.begin()
        advanceUntilIdle()
        verify(sparkRepo).start(0)

        val other = WalletStart(
            testDispatcher, gate, foreground, connectivityRepo, recovery, starter,
            { walletRepo }, { lightningRepo }, { sparkRepo }, { swaps },
        )
        openSavings = {}
        connectSpark = { awaitCancellation() }
        other.begin()
        advanceUntilIdle()
        verify(starter, times(2)).ensureOpen(0)
        // Only the savings that opened went on
        verify(lightningRepo).retryOrdinaryFollowup()
    }

    @Test
    fun `nothing starts while the gate is shut, and both start once it opens`() = test {
        val closed = listOf<Pair<() -> Unit, () -> Unit>>(
            { gate.setWiping(true) } to { gate.setWiping(false) },
            { gate.setRecoveryMode(true) } to { gate.setRecoveryMode(false) },
            { gate.setRestoreAnswered(false) } to { gate.setRestoreAnswered(true) },
        )
        closed.first().first()
        sut.begin()
        advanceUntilIdle()
        verifyStarts(0)

        closed.forEachIndexed { index, (shut, open) ->
            shut()
            // Longer than any limit an earlier version gave a restore
            advanceTimeBy(30.minutes)
            isOnline.value = ConnectivityState.DISCONNECTED
            runCurrent()
            isOnline.value = ConnectivityState.CONNECTED
            leaveAndReturn()
            advanceUntilIdle()
            verifyStarts(index)

            open()
            advanceUntilIdle()
            verifyStarts(index + 1)
        }
    }

    @Test
    fun `a start refused while the gate is open opens nothing, and the next foreground tries again`() = test {
        var hasWords = false
        val keychain = mock<Keychain> {
            on { exists(Keychain.Key.BIP39_MNEMONIC.name) } doAnswer { hasWords }
        }
        val refusing = WalletGate(keychain, ProfileRemovalStore.inMemoryForTesting())
        val refused = WalletStart(
            testDispatcher, refusing, foreground, connectivityRepo, recovery, starter,
            { walletRepo }, { lightningRepo }, { sparkRepo }, { swaps },
        )
        assertTrue(refusing.state.value.isOpen)
        refused.begin()
        advanceUntilIdle()
        verifyStarts(0)

        hasWords = true
        leaveAndReturn()
        advanceUntilIdle()
        verifyStarts(1)
    }

    @Test
    fun `a start that failed is tried again at the next foreground and when the network returns`() = test {
        connectSpark = { Result.failure(IllegalStateException("no operator")) }
        openSavings = { error("no storage") }
        sut.begin()
        advanceUntilIdle()
        verifyStarts(1)

        foreground.set(false)
        advanceUntilIdle()
        verifyStarts(1)
        foreground.set(true)
        advanceUntilIdle()
        verifyStarts(2)

        isOnline.value = ConnectivityState.DISCONNECTED
        advanceUntilIdle()
        verifyStarts(2)
        isOnline.value = ConnectivityState.CONNECTED
        advanceUntilIdle()
        verifyStarts(3)
    }

    @Test
    fun `an accepted send without its activity is tried again at each foreground without a server`() = test {
        isOnline.value = ConnectivityState.DISCONNECTED
        sut.begin()
        advanceUntilIdle()
        verify(lightningRepo).retryOrdinaryFollowup()

        leaveAndReturn()
        advanceUntilIdle()
        verify(lightningRepo, times(2)).retryOrdinaryFollowup()
    }

    @Test
    fun `requests that come during a start make one more start`() = test {
        val hold = CompletableDeferred<Unit>()
        connectSpark = { Result.success(hold.await()) }
        sut.begin()
        repeat(3) {
            leaveAndReturn()
        }
        advanceUntilIdle()
        verify(sparkRepo).start(0)

        hold.complete(Unit)
        advanceUntilIdle()
        verify(sparkRepo, times(2)).start(0)
    }

    @Test
    fun `a wipe ends a start that runs, waits for it, and the next wallet gets its own`() = test {
        val hasEnded = CompletableDeferred<Unit>()
        var isEnding = false
        connectSpark = {
            try {
                awaitCancellation()
            } finally {
                isEnding = true
                withContext(NonCancellable) { hasEnded.await() }
            }
        }
        sut.begin()
        advanceUntilIdle()

        var isDeleting = false
        val wipe = async {
            gate.setWiping(true)
            recovery.takeOverIdentity(1.minutes) {
                isDeleting = true
                walletState.value = WalletState(walletExists = false)
            }
            gate.setWiping(false)
        }
        runCurrent()
        assertTrue(isEnding)
        assertFalse(isDeleting)

        hasEnded.complete(Unit)
        advanceUntilIdle()
        assertTrue(wipe.isCompleted)
        assertTrue(isDeleting)
        verify(sparkRepo).start(0)

        connectSpark = { Result.success(Unit) }
        walletState.value = WalletState(walletExists = true)
        advanceUntilIdle()
        verify(sparkRepo, times(2)).start(0)
    }

    @Test
    fun `a start waits for the create that made the wallet`() = test {
        walletState.value = WalletState(walletExists = false)
        sut.begin()
        val hold = CompletableDeferred<Unit>()
        launch {
            recovery.withIdentityChange {
                walletState.value = WalletState(walletExists = true)
                hold.await()
            }
        }
        advanceUntilIdle()
        verify(sparkRepo, never()).start(any(), any())

        hold.complete(Unit)
        advanceUntilIdle()
        verifyStarts(1)
    }

    @Test
    fun `savings open with the server the settings name`() = test {
        val calls = mutableListOf<String>()
        whenever(starter.compareServer()).thenAnswer { calls += "server" }
        openSavings = { calls += "open" }
        sut.begin()
        advanceUntilIdle()
        assertEquals(listOf("server", "open"), calls)
    }
}
