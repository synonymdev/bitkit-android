package to.bitkit.onchain

import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.OnchainWalletException
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.spy
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.ProfileRemovalScope
import to.bitkit.data.ProfileRemovalState
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.WatchOnlyAccountStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.WalletBackupRestorePendingError
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.ConnectivityRepo
import to.bitkit.repositories.ConnectivityState
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.SparkState
import to.bitkit.repositories.SparkWithdrawal
import to.bitkit.repositories.WalletRepo
import to.bitkit.repositories.WalletState
import to.bitkit.repositories.WatchOnlyAccountRepo
import to.bitkit.repositories.WatchOnlyAccountsWork
import to.bitkit.services.AppForeground
import to.bitkit.services.NodeServiceFgState
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.InMemoryDataStore
import to.bitkit.utils.ServiceError
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime

/** When the wallet opens, syncs and scans, on virtual time. */
@OptIn(ExperimentalTime::class, ExperimentalCoroutinesApi::class)
class OnchainWalletStarterTest : BaseUnitTest(StandardTestDispatcher()) {
    private companion object {
        const val RESET = "00000000-0000-0000-0000-000000000001"
        const val OTHER_SERVER = "tcp://other:50001"
        val DONE = OnchainWalletFacts(
            syncedOnce = true,
            completeOnce = true,
            scanOwed = false,
            importOwed = false,
            syncOwed = false,
        )
        val OWING = DONE.copy(syncedOnce = false, completeOnce = false, scanOwed = true)
        val TICK = 1.seconds / 1000
    }

    /** What the wallet service is and was asked to do. */
    private var openIndex: Int? = null
    private var facts = DONE
    private val calls = mutableListOf<String>()
    private val openErrors = ArrayDeque<Throwable>()
    private var openHold: Hold? = null
    private var syncError: Throwable? = null
    private var syncHold: Hold? = null
    private var scanHold: Hold? = null
    private var onScan: () -> Boolean = {
        facts = DONE
        true
    }
    private var runningImport: Hold? = null
    private var onImport: () -> Unit = {}
    private var onRaise: () -> Unit = {}
    private var syncForCancel: suspend () -> Unit = {}
    private val types = mutableListOf(AddressType.P2WPKH)
    private val watched = mutableListOf<OnchainAccount>()

    private val wallet = mock<OnchainWalletService>()
    private val walletState = MutableStateFlow(WalletState())
    private val walletRepo = mock<WalletRepo> {
        on { walletState } doReturn this@OnchainWalletStarterTest.walletState
        on { walletExists() } doAnswer { isSeedThere }
    }
    private var isSeedThere = true
    private val restoring = MutableStateFlow(false)
    private val backupRepo = mock<BackupRepo> { on { restoreInProgress } doReturn restoring }
    private val network = MutableStateFlow(ConnectivityState.CONNECTED)
    private val connectivityRepo = mock<ConnectivityRepo> { on { isOnline } doReturn network }
    private val foreground = AppForeground()
    private val nodeService = NodeServiceFgState()
    private val keychain = mock<Keychain>()
    private val removalData = spy(InMemoryDataStore(ProfileRemovalState()))
    private val profileRemoval = ProfileRemovalStore(removalData)
    private val settings = MutableStateFlow(SettingsData(addressTypesToMonitor = listOf("nativeSegwit")))
    private val settingsStore = mock<SettingsStore> { on { data } doReturn settings }
    private val watchOnlyAccountStore = mock<WatchOnlyAccountStore>()
    private val watchOnlyAccountRepo = mock<WatchOnlyAccountRepo>()
    private val watchOnlyAccountsWork = mock<WatchOnlyAccountsWork>()
    private val recoveryMode = MutableStateFlow(false)
    private val lightningRepo = mock<LightningRepo> { on { isRecoveryMode } doReturn recoveryMode }
    private val spark = MutableStateFlow(SparkState())
    private val sparkRepo = mock<SparkRepo> { on { state } doReturn spark }

    /** The server the wallet is on, and what the next changes of it do. */
    private var server = settings.value.electrumServer
    private val serverErrors = ArrayDeque<Throwable>()
    private val syncErrors = ArrayDeque<Throwable>()
    private var serverHold: Hold? = null
    private val readiness = OnchainReadiness()
    private lateinit var sut: OnchainWalletStarter

    @Before
    fun setUp() {
        whenever { watchOnlyAccountStore.load() }.thenReturn(emptyList())
        stubWallet()
        sut = OnchainWalletStarter(
            bgDispatcher = testDispatcher,
            wallet = wallet,
            readiness = readiness,
            walletRepo = { walletRepo },
            lightningRepo = { lightningRepo },
            backupRepo = { backupRepo },
            connectivityRepo = connectivityRepo,
            appForeground = foreground,
            nodeServiceFgState = nodeService,
            keychain = keychain,
            profileRemovalStore = profileRemoval,
            settingsStore = settingsStore,
            watchOnlyAccountStore = watchOnlyAccountStore,
            watchOnlyAccountRepo = { watchOnlyAccountRepo },
            watchOnlyAccountsWork = watchOnlyAccountsWork,
            sparkRepo = { sparkRepo },
            clock = Clock.System,
        )
        sut.timeSource = testDispatcher.scheduler.timeSource
    }

    @Suppress("LongMethod")
    private fun stubWallet() {
        whenever(wallet.openWalletIndex).thenAnswer { openIndex }
        whenever(wallet.setSyncOwedHandler(any())).thenAnswer {
            onRaise = it.getArgument(0)
            Unit
        }
        whenever(wallet.setSyncHandler(any())).thenAnswer {
            syncForCancel = it.getArgument(0)
            Unit
        }
        whenever { wallet.open(any()) }.doSuspendableAnswer {
            calls += "open"
            openHold?.pass()
            openErrors.removeFirstOrNull()?.let { error -> throw error }
            openIndex = it.getArgument(0)
            OnchainWalletOpenResult()
        }
        whenever { wallet.moveStoreAside(any()) }.doSuspendableAnswer { calls += "moveAside" }
        whenever { wallet.facts() }.thenAnswer { if (openIndex == null) throw OnchainWalletNotOpen() else facts }
        whenever { wallet.sync() }.doSuspendableAnswer {
            calls += "sync"
            syncHold?.pass()
            syncErrors.removeFirstOrNull()?.let { error -> throw error }
            syncError?.let { error -> throw error }
            facts = facts.copy(syncedOnce = true, completeOnce = !facts.importOwed, syncOwed = false)
        }
        whenever { wallet.stop() }.doSuspendableAnswer {
            calls += "stop"
            openIndex = null
        }
        whenever { wallet.electrumServer() }.thenAnswer { server }
        whenever { wallet.setElectrumServer(any()) }.doSuspendableAnswer {
            calls += "server"
            serverHold?.pass()
            serverErrors.removeFirstOrNull()?.let { error -> throw error }
            server = it.getArgument(0)
            facts = facts.copy(syncedOnce = true, syncOwed = false)
        }
        whenever { wallet.runOwedScan() }.doSuspendableAnswer {
            calls += "scan"
            scanHold?.pass()
            onScan()
        }
        whenever { wallet.waitForRunningImport() }.doSuspendableAnswer {
            val hold = runningImport ?: return@doSuspendableAnswer false
            hold.pass()
            runningImport = null
            onImport()
            true
        }
        whenever { wallet.importLdkIndexes(any()) }.doSuspendableAnswer {
            calls += "import(${it.getArgument<Boolean>(0)})"
            Unit
        }
        whenever { wallet.monitoredAddressTypes() }.thenAnswer { types.toList() }
        whenever { wallet.accounts() }.thenAnswer { watched.toList() }
        whenever { wallet.addMonitoredAddressType(any()) }.thenAnswer {
            types += it.getArgument<AddressType>(0)
            Unit
        }
        whenever { wallet.setPrimaryAddressType(any()) }.thenAnswer {
            types.remove(it.getArgument<AddressType>(0))
            types.add(0, it.getArgument(0))
            Unit
        }
    }

    /** The end of a test runs all timers that are left. Without a wallet the starter sets no new one. */
    private fun starterTest(block: suspend TestScope.() -> Unit) = test {
        try {
            block()
        } finally {
            openIndex = null
            setWalletExists(false)
            runCurrent()
        }
    }

    private fun count(call: String) = calls.count { it == call }

    private fun state() = readiness.state.value

    private fun setWalletExists(exists: Boolean) = walletState.update { it.copy(walletExists = exists) }

    /** The app on screen with an open wallet that has [facts], and everything done that is due at once. */
    private fun TestScope.givenStarted(facts: OnchainWalletFacts = DONE, inFront: Boolean = true) {
        this@OnchainWalletStarterTest.facts = facts
        foreground.set(inFront)
        setWalletExists(true)
        sut.start(mock())
        settle()
    }

    /** Past the moment by which the starter takes a leave of the screen for one. */
    private fun TestScope.settle() = runCurrent()

    private fun TestScope.advance(duration: Duration) {
        advanceTimeBy(duration)
        runCurrent()
    }

    // region open

    @Test
    fun `a wallet that exists is opened with no screen alive, and only once by two callers`() = starterTest {
        val hold = Hold().also { openHold = it }
        sut.start(mock())
        settle()
        assertEquals(0, count("open"))

        setWalletExists(true)
        settle()
        val callers = List(2) { async { sut.ensureOpen() } }
        settle()
        assertFalse(callers.any { it.isCompleted })
        hold.release()
        settle()

        assertTrue(callers.all { it.isCompleted })
        sut.ensureOpen()
        assertEquals(1, count("open"))
    }

    @Test
    fun `an open that takes longer than 5 seconds reads as catching up`() = starterTest {
        foreground.set(true)
        sut.start(mock())
        settle()
        readiness.update { it.copy(phase = OnchainWalletPhase.Opening) }
        advance(1.minutes)
        assertEquals(OnchainWalletPhase.Opening, state().phase, "no wallet yet")

        val hold = Hold().also { openHold = it }
        setWalletExists(true)
        advance(5.seconds - TICK)
        assertEquals(OnchainWalletPhase.Opening, state().phase)
        advance(TICK)
        assertEquals(OnchainWalletPhase.CatchingUp, state().phase)

        hold.release()
        settle()
        assertEquals(OnchainWalletPhase.Ready, state().phase)
    }

    @Test
    fun `an open that fails throws nothing and is tried after 1, 2, 4, 8, 16, 30 and 30 seconds`() = starterTest {
        repeat(20) { openErrors += OnchainWalletException.Persistence("disk full") }
        sut.start(mock())
        setWalletExists(true)
        settle()
        sut.ensureOpen()
        val tries = count("open")
        assertEquals(OnchainWalletPhase.Unavailable(OnchainUnavailableCause.STORAGE), state().phase)

        // The try of ensureOpen counts as the second failure
        listOf(2, 4, 8, 16, 30, 30).forEachIndexed { index, wait ->
            advance(wait.seconds - TICK)
            assertEquals(tries + index, count("open"))
            advance(TICK)
            assertEquals(tries + index + 1, count("open"))
        }

        openErrors.clear()
        advance(30.seconds)
        assertEquals(OnchainWalletPhase.Ready, state().phase)
        val opened = count("open")
        advance(5.minutes)
        assertEquals(opened, count("open"))
    }

    @Test
    fun `an open that failed is tried again when the app comes to the front`() = starterTest {
        repeat(6) { openErrors += IllegalStateException("no") }
        givenStarted(inFront = false)
        advance(20.seconds)
        val tries = count("open")
        openErrors.clear()

        foreground.set(true)
        settle()

        assertEquals(tries + 1, count("open"))
        assertEquals(0, openIndex)
    }

    @Test
    fun `an action that needs the closed wallet opens it again, and only a wallet that exists`() = starterTest {
        openErrors += OnchainWalletOpenError.AppUpdateRequired(IllegalStateException())
        givenStarted()
        readiness.requestOpen()
        settle()
        assertEquals(2, count("open"))
        assertEquals(0, openIndex)

        openIndex = null
        setWalletExists(false)
        settle()
        readiness.requestOpen()
        settle()
        assertEquals(2, count("open"))
    }

    @Test
    fun `a store of a newer version is tried once and not again`() = starterTest {
        openErrors += OnchainWalletOpenError.AppUpdateRequired(IllegalStateException())
        givenStarted()
        advance(5.minutes)
        foreground.set(false)
        advance(5.seconds)
        foreground.set(true)
        advance(5.seconds)

        assertEquals(listOf("open"), calls)
        assertEquals(OnchainWalletPhase.Unavailable(OnchainUnavailableCause.UPDATE_REQUIRED), state().phase)
    }

    @Test
    fun `a store of another wallet is moved aside once`() = starterTest {
        openErrors += OnchainWalletOpenError.StoreOfAnotherWallet(IllegalStateException())
        givenStarted()
        assertEquals(listOf("open", "moveAside", "open", "sync"), calls)

        // The same error again is a fault in the comparison, and moving would lose the store that was moved
        calls.clear()
        openIndex = null
        repeat(2) { openErrors += OnchainWalletOpenError.StoreOfAnotherWallet(IllegalStateException()) }
        sut.ensureOpen()
        advance(5.minutes)
        assertEquals(listOf("open"), calls)
        assertEquals(OnchainWalletPhase.Unavailable(OnchainUnavailableCause.OTHER_WALLET), state().phase)
    }

    @Test
    fun `a wipe that begins while a store is moved aside stops the second open`() = starterTest {
        openErrors += OnchainWalletOpenError.StoreOfAnotherWallet(IllegalStateException())
        whenever { wallet.moveStoreAside(any()) }.doSuspendableAnswer {
            calls += "moveAside"
            sut.setWiping(true)
        }
        calls.clear()
        givenStarted()
        advance(5.minutes)

        assertEquals(listOf("open", "moveAside"), calls)
        // What a wallet that takes long to open shows
        assertEquals(OnchainWalletPhase.CatchingUp, state().phase, "a wipe is no fault of the wallet")

        // A wipe that failed leaves the wallet there
        sut.setWiping(false)
        settle()
        assertEquals(0, openIndex)
    }

    @Test
    fun `nothing opens or syncs while a reset is pending, and the end of the reset opens`() = starterTest {
        profileRemoval.withAccess(RESET, ProfileRemovalScope.WALLET_WIPE) { profileRemoval.begin(RESET) }
        givenStarted()

        sut.ensureOpen()
        sut.retry()
        assertIs<OnchainWalletNotOpen>(sut.sync(OnchainSyncReason.PULL_TO_REFRESH).exceptionOrNull())
        advance(5.minutes)
        assertEquals(emptyList(), calls)

        sut.setWiping(true)
        profileRemoval.withAccess(RESET, ProfileRemovalScope.WALLET_WIPE) { profileRemoval.complete(RESET) }
        sut.setWiping(false)
        settle()
        assertEquals(1, count("open"))
        assertTrue(count("sync") > 0)
    }

    @Test
    fun `an open wallet neither syncs nor scans while a reset is pending`() = starterTest {
        givenStarted()
        calls.clear()
        facts = OWING
        profileRemoval.withAccess(RESET, ProfileRemovalScope.WALLET_WIPE) { profileRemoval.begin(RESET) }

        assertIs<OnchainWalletNotOpen>(sut.sync(OnchainSyncReason.PULL_TO_REFRESH).exceptionOrNull())
        assertFalse(sut.isHistoryComplete())
        advance(5.minutes)

        assertEquals(emptyList(), calls)
    }

    @Test
    fun `a reset that cannot be read counts as pending, and the wallet opens once it can`() = starterTest {
        whenever(removalData.data).thenReturn(flow { throw IOException("disk") })
        givenStarted()
        advance(5.minutes)
        assertEquals(emptyList(), calls)

        whenever(removalData.data).thenReturn(MutableStateFlow(ProfileRemovalState()))
        sut.ensureOpen()
        assertEquals(1, count("open"))
    }

    @Test
    fun `the removal of a profile alone holds nothing back`() = starterTest {
        profileRemoval.withAccess(RESET, ProfileRemovalScope.PROFILE) { profileRemoval.begin(RESET) }
        givenStarted()

        assertEquals(1, count("open"))
        assertTrue(count("sync") > 0)
    }

    @Test
    fun `the sync before a cancel is a round like any other, and its failure reaches the cancel`() = starterTest {
        givenStarted()
        calls.clear()
        var rounds = 0
        val collecting = launch { sut.rounds.collect { rounds++ } }
        settle()

        syncForCancel()
        settle()
        assertEquals(listOf("sync"), calls)
        assertEquals(1, rounds)

        syncError = IOException("refused")
        assertIs<IOException>(runCatching { syncForCancel() }.exceptionOrNull())
        assertTrue(state().isLastSyncFailed)
        collecting.cancelAndJoin()
    }

    @Test
    fun `a sync that ended because an account was unloaded runs once more at once and is no failure`() = starterTest {
        givenStarted()
        calls.clear()
        val failures = mutableListOf<Boolean>()
        var rounds = 0
        val collecting = launch { sut.rounds.collect { rounds++ } }
        val watching = launch { readiness.state.collect { failures += it.isLastSyncFailed } }
        settle()

        syncErrors += OnchainWalletException.SyncSuperseded()
        assertTrue(sut.sync(OnchainSyncReason.RETRY).isSuccess)
        settle()
        assertEquals(listOf("sync", "sync"), calls)
        assertEquals(1, rounds)
        assertFalse(true in failures)

        // A second one in a row is neither a failure nor a sync, and the next sync comes with the timer
        calls.clear()
        val lastSyncAt = state().lastSyncAt
        repeat(2) { syncErrors += OnchainWalletException.SyncSuperseded() }
        assertTrue(sut.sync(OnchainSyncReason.RETRY).isFailure)
        settle()
        assertEquals(listOf("sync", "sync"), calls)
        assertEquals(1, rounds)
        assertEquals(lastSyncAt, state().lastSyncAt)
        assertFalse(true in failures)
        advance(OnchainWalletStarter.SYNC_INTERVAL_IN_FRONT - TICK)
        assertEquals(2, calls.size)
        advance(TICK)
        assertEquals(3, calls.size)
        assertEquals(2, rounds)
        assertFalse(true in failures)

        // Another error is not repeated
        calls.clear()
        syncErrors += IOException("refused")
        assertTrue(sut.sync(OnchainSyncReason.RETRY).isFailure)
        settle()
        assertEquals(listOf("sync"), calls)
        collecting.cancelAndJoin()
        watching.cancelAndJoin()
    }

    @Test
    fun `a first sync that an unloaded account ended twice leaves the wallet syncing`() = starterTest {
        repeat(2) { syncErrors += OnchainWalletException.SyncSuperseded() }
        givenStarted(OWING)
        assertEquals(2, count("sync"))
        assertTrue(state().isSyncing)
        assertFalse(state().isLastSyncFailed)
        assertFalse(state().isFirstSyncOver)
        assertNull(state().lastSyncAt)

        advance(1.seconds)
        assertEquals(listOf("open", "sync", "sync", "sync", "scan", "sync"), calls)
        assertTrue(state().isFirstSyncOver)
    }

    @Test
    fun `a missing seed ends the tries until a wallet exists again`() = starterTest {
        openErrors += ServiceError.MnemonicNotFound()
        givenStarted()
        advance(5.minutes)
        assertEquals(listOf("open"), calls)

        setWalletExists(false)
        settle()
        setWalletExists(true)
        settle()
        assertEquals(2, count("open"))
        assertEquals(0, openIndex)
    }

    @Test
    fun `nothing opens or syncs behind the gate of a wipe, whoever asks`() = starterTest {
        givenStarted()
        calls.clear()
        openIndex = null
        sut.setWiping(true)

        sut.ensureOpen()
        assertIs<OnchainWalletNotOpen>(sut.sync(OnchainSyncReason.PULL_TO_REFRESH).exceptionOrNull())
        foreground.set(false)
        advance(5.seconds)
        foreground.set(true)
        network.value = ConnectivityState.DISCONNECTED
        settle()
        network.value = ConnectivityState.CONNECTED
        sut.retry()
        advance(5.minutes)
        assertEquals(emptyList(), calls)

        setWalletExists(false)
        settle()
        sut.setWiping(false)
        settle()
        assertEquals(emptyList(), calls)
        setWalletExists(true)
        settle()
        assertEquals(1, count("open"))
    }

    @Test
    fun `nothing opens while the keychain has a wipe to finish`() = starterTest {
        whenever(keychain.loadWipePending()).thenReturn("pending")
        givenStarted()
        sut.ensureOpen()
        assertEquals(emptyList(), calls)
    }

    @Test
    fun `a retry ends when the wallet is gone`() = starterTest {
        repeat(9) { openErrors += IllegalStateException("no") }
        givenStarted()
        setWalletExists(false)
        settle()
        val tries = count("open")
        advance(5.minutes)
        assertEquals(tries, count("open"))
    }

    @Test
    fun `an open waits for a restore, and for 30 seconds at most`() = starterTest {
        restoring.value = true
        givenStarted()
        advance(29.seconds)
        assertEquals(0, count("open"))
        restoring.value = false
        settle()
        assertEquals(1, count("open"))

        openIndex = null
        restoring.value = true
        val open = async { sut.ensureOpen() }
        advance(30.seconds)
        assertTrue(open.isCompleted)
        assertEquals(2, count("open"))
    }

    @Test
    fun `an open loads the types and accounts the settings name and removes none`() = starterTest {
        types += AddressType.P2SH
        settings.value = SettingsData(
            selectedAddressType = "taproot",
            addressTypesToMonitor = listOf("nativeSegwit", "legacy", "taproot"),
        )
        givenStarted()

        assertEquals(AddressType.P2TR, types.first())
        assertEquals(setOf(AddressType.P2TR, AddressType.P2WPKH, AddressType.P2PKH, AddressType.P2SH), types.toSet())
        verify(wallet).applyReservations()

        // Again after a restore: nothing is missing any more
        val loaded = types.toList()
        sut.reconcileWithSettings()
        assertEquals(loaded, types)
    }

    // endregion

    // region sync

    @Test
    fun `in front the next sync starts 10 seconds after the last one ended`() = starterTest {
        givenStarted()
        val syncs = count("sync")
        val hold = Hold().also { syncHold = it }
        advance(10.seconds)
        assertEquals(syncs + 1, count("sync"))
        advance(30.seconds)
        assertEquals(syncs + 1, count("sync"))

        syncHold = null
        hold.release()
        settle()
        advance(10.seconds - TICK)
        assertEquals(syncs + 1, count("sync"))
        advance(TICK)
        assertEquals(syncs + 2, count("sync"))
    }

    @Test
    fun `off the screen it syncs every 120 seconds with the service and never without it`() = starterTest {
        givenStarted(inFront = false)
        assertEquals(listOf("open"), calls)
        advance(10.minutes)
        assertEquals(0, count("sync"))

        nodeService.setForegroundServiceRunning(true)
        settle()
        assertEquals(1, count("sync"))
        advance(119.seconds)
        assertEquals(1, count("sync"))
        advance(1.seconds)
        assertEquals(2, count("sync"))

        nodeService.setForegroundServiceRunning(false)
        advance(10.minutes)
        assertEquals(2, count("sync"))
    }

    @Test
    fun `a rotation is not a leave`() = starterTest {
        givenStarted()
        val syncs = count("sync")
        foreground.set(false)
        advance(500.seconds / 1000)
        foreground.set(true)
        settle()
        assertEquals(syncs, count("sync"))

        foreground.set(false)
        advance(2.seconds)
        foreground.set(true)
        settle()
        assertEquals(syncs + 1, count("sync"))
    }

    @Test
    fun `offline nothing syncs, and the network's return syncs at once`() = starterTest {
        network.value = ConnectivityState.DISCONNECTED
        givenStarted(OWING)
        advance(5.minutes)
        assertEquals(listOf("open"), calls)
        assertTrue(state().isCatchingUp)
        assertEquals(OnchainAddressWait.OFFLINE, state().addressWait())

        // Android could not check this network, which some phones never do
        network.value = ConnectivityState.CONNECTING
        settle()
        assertEquals(listOf("open", "sync", "scan", "sync"), calls)
        assertEquals(OnchainWalletPhase.Ready, state().phase)
    }

    @Test
    fun `a caller joins the sync that runs and hears how it ended`() = starterTest {
        givenStarted()
        val hold = Hold().also { syncHold = it }
        syncError = IllegalStateException("server")
        val callers = List(2) { async { sut.sync(OnchainSyncReason.PULL_TO_REFRESH) } }
        settle()
        val syncs = count("sync")
        hold.release()
        settle()

        assertTrue(callers.all { it.await().isFailure })
        assertEquals(syncs, count("sync"))
        assertTrue(state().isLastSyncFailed)
        syncHold = null
        syncError = null
        assertTrue(sut.sync(OnchainSyncReason.PULL_TO_REFRESH).isSuccess)
        assertFalse(state().isLastSyncFailed)
    }

    @Test
    fun `a caller that gives up leaves the sync running`() = starterTest {
        givenStarted()
        val hold = Hold().also { syncHold = it }
        val caller = launch { sut.sync(OnchainSyncReason.PULL_TO_REFRESH) }
        settle()
        val before = state().lastSyncAt
        caller.cancelAndJoin()
        syncHold = null
        hold.release()
        settle()
        assertFalse(state().isLastSyncFailed)
        assertTrue(checkNotNull(state().lastSyncAt) >= checkNotNull(before))
    }

    @Test
    fun `ten floors that rise during a sync cost one more`() = starterTest {
        givenStarted()
        val hold = Hold().also { syncHold = it }
        advance(10.seconds)
        val syncs = count("sync")
        repeat(10) { onRaise() }
        settle()
        syncHold = null
        // The sync that runs began without them
        whenever { wallet.facts() }.thenAnswer { DONE.copy(syncOwed = count("sync") == syncs) }
        hold.release()
        settle()

        assertEquals(syncs + 1, count("sync"))
        advance(9.seconds)
        assertEquals(syncs + 1, count("sync"))
    }

    @Test
    fun `a floor that rises asks for a sync at once, and one that stays owed waits`() = starterTest {
        givenStarted()
        val syncs = count("sync")
        whenever { wallet.facts() }.thenReturn(DONE.copy(syncOwed = true))
        onRaise()
        settle()

        assertEquals(syncs + 1, count("sync"))
        advance(1.seconds)
        assertEquals(syncs + 2, count("sync"))
        advance(1.seconds)
        assertEquals(syncs + 2, count("sync"))
        advance(1.seconds)
        assertEquals(syncs + 3, count("sync"))
    }

    @Test
    fun `the screens hear at once that an account hands out no more before its scan`() = starterTest {
        givenStarted()
        val told = argumentCaptor<() -> Unit>()
        verify(wallet).setFactsHandler(told.capture())
        whenever { wallet.facts() }.thenReturn(OWING.copy(handsOutBeforeScan = true))
        told.firstValue()
        settle()
        assertTrue(readiness.state.value.handsOutBeforeScan)

        whenever { wallet.facts() }.thenReturn(OWING)
        told.firstValue()
        settle()

        assertFalse(readiness.state.value.handsOutBeforeScan)
    }

    @Test
    fun `the wallet hears of the start of the node, and a record that fails stops none`() = starterTest {
        whenever { wallet.nodeStarts(0) }.thenAnswer { throw IOException("disk full") }
        sut.beforeNodeStarts(0)
        verify(wallet).nodeStarts(0)
    }

    @Test
    fun `after the start of the node the indexes are read again before the sync`() = starterTest {
        givenStarted()
        calls.clear()
        sut.afterNodeStarted()
        settle()
        assertEquals(listOf("import(true)", "sync"), calls)
    }

    @Test
    fun `money at the watched address asks for a sync, also at the first reading`() = starterTest {
        givenStarted()
        var sats = 0uL
        whenever { wallet.addressBalanceSats(any()) }.thenAnswer { sats }
        val syncs = count("sync")
        val seen = mutableListOf<ULong>()
        val watching = launch { sut.watchAddress("bcrt1q").collect { seen += it } }
        settle()
        assertEquals(syncs, count("sync"))

        sats = 500uL
        advance(5.seconds)
        assertEquals(listOf(0uL, 500uL), seen)
        assertEquals(syncs + 1, count("sync"))
        watching.cancelAndJoin()

        val again = launch { sut.watchAddress("bcrt1q").collect { seen += it } }
        settle()
        assertEquals(syncs + 2, count("sync"))
        again.cancelAndJoin()
    }

    @Test
    fun `a stalled request for the watched address holds up no later one, and its late answer is not used`() =
        starterTest {
            givenStarted()
            val stalled = CompletableDeferred<ULong>()
            var asked = 0
            whenever { wallet.addressBalanceSats(any()) }.doSuspendableAnswer {
                if (++asked == 1) stalled.await() else 500uL
            }
            val seen = mutableListOf<ULong>()
            val watching = launch { sut.watchAddress("bcrt1q").collect { seen += it } }
            advance(14.seconds)
            assertEquals(1, asked)
            val syncs = count("sync")

            advance(1.seconds)
            assertEquals(listOf(500uL), seen)
            assertEquals(syncs + 1, count("sync"))

            stalled.complete(0uL)
            advance(5.seconds)
            assertEquals(listOf(500uL), seen)
            assertEquals(syncs + 1, count("sync"))
            watching.cancelAndJoin()
        }

    @Test
    fun `no request for the watched address is made while three stalled ones are open`() = starterTest {
        givenStarted()
        val stalled = mutableListOf<CompletableDeferred<ULong>>()
        whenever { wallet.addressBalanceSats(any()) }.doSuspendableAnswer {
            CompletableDeferred<ULong>().also { stalled += it }.await()
        }
        // Also those a screen left behind
        val left = launch { sut.watchAddress("bcrt1q").collect {} }
        settle()
        left.cancelAndJoin()
        val watching = launch { sut.watchAddress("bcrt1q").collect {} }
        advance(2.minutes)
        assertEquals(3, stalled.size)

        stalled.first().complete(0uL)
        advance(5.seconds)
        assertEquals(4, stalled.size)
        watching.cancelAndJoin()
    }

    @Test
    fun `another server is asked for the watched address although three requests stalled at the one before`() =
        starterTest {
            givenStarted()
            val asked = mutableListOf<String>()
            whenever { wallet.addressBalanceSats(any()) }.doSuspendableAnswer {
                asked += server
                if (server == OTHER_SERVER) 500uL else awaitCancellation()
            }
            val seen = mutableListOf<ULong>()
            val watching = launch { sut.watchAddress("bcrt1q").collect { seen += it } }
            advance(2.minutes)
            assertEquals(3, asked.size)

            val first = server
            settings.update { it.copy(electrumServer = OTHER_SERVER) }
            server = OTHER_SERVER
            advance(10.seconds)
            assertEquals(OTHER_SERVER, asked[3])
            assertEquals(listOf(500uL), seen)

            settings.update { it.copy(electrumServer = first) }
            server = first
            advance(1.minutes)
            assertEquals(3, asked.count { it == first })
            watching.cancelAndJoin()
        }

    // endregion

    // region scan

    @Test
    fun `an owed scan starts after a sync that succeeded, and a sync follows it`() = starterTest {
        syncError = IllegalStateException("server")
        givenStarted(OWING)
        assertEquals(0, count("scan"))
        syncError = null
        advance(1.seconds)

        assertEquals(listOf("open", "sync", "sync", "scan", "sync"), calls)
        assertFalse(state().scanOwed)
    }

    @Test
    fun `no scan starts off the screen, and one that runs is not ended by leaving`() = starterTest {
        nodeService.setForegroundServiceRunning(true)
        givenStarted(OWING, inFront = false)
        advance(10.minutes)
        assertEquals(0, count("scan"))

        val hold = Hold().also { scanHold = it }
        foreground.set(true)
        settle()
        assertEquals(1, count("scan"))
        foreground.set(false)
        advance(5.minutes)
        assertTrue(state().isScanRunning)
        assertIs<OnchainScanRunning>(sut.sync(OnchainSyncReason.PULL_TO_REFRESH).exceptionOrNull())
        hold.release()
        settle()
        assertFalse(state().isScanRunning)
        assertFalse(state().scanOwed)
    }

    @Test
    fun `an import that comes late goes into a sync before the scan`() = starterTest {
        val import = Hold().also { runningImport = it }
        onImport = { facts = facts.copy(importOwed = false) }
        givenStarted(OWING.copy(importOwed = true))
        assertEquals(listOf("open", "sync"), calls)
        assertTrue(state().isCatchingUp)

        import.release()
        settle()
        assertEquals(listOf("open", "sync", "sync", "scan", "sync"), calls)
    }

    @Test
    fun `an import that ends during a sync gets one more sync before the scan`() = starterTest {
        val hold = Hold()
        whenever { wallet.sync() }.doSuspendableAnswer {
            calls += "sync"
            // As the service: only a sync that began without a debt to the import finds the coins complete
            val isComplete = !facts.importOwed
            if (count("sync") == 1) hold.pass()
            facts = facts.copy(syncedOnce = true, completeOnce = facts.completeOnce || isComplete)
        }
        calls.clear()
        var couldSendAtScan = false
        onScan = {
            couldSendAtScan = facts.completeOnce
            facts = DONE
            true
        }
        givenStarted(OWING.copy(importOwed = true))
        facts = facts.copy(importOwed = false)
        hold.release()
        settle()

        assertEquals(listOf("open", "sync", "sync", "scan", "sync"), calls)
        assertTrue(couldSendAtScan)
    }

    @Test
    fun `an import that ended just before the scan goes into a sync first`() = starterTest {
        whenever { wallet.waitForRunningImport() }.doSuspendableAnswer {
            facts = facts.copy(importOwed = false)
            false
        }
        givenStarted(OWING.copy(importOwed = true))

        assertEquals(listOf("open", "sync", "sync", "scan", "sync"), calls)
    }

    @Test
    fun `an import that fails holds the scan back no longer`() = starterTest {
        val import = Hold().also { runningImport = it }
        givenStarted(OWING.copy(importOwed = true))
        import.release()
        settle()
        assertEquals(listOf("open", "sync", "scan", "sync"), calls)
    }

    @Test
    fun `a failed scan is tried after 1, 2, 4, 8, 10 and 10 minutes`() = starterTest {
        onScan = { throw IllegalStateException("server") }
        givenStarted(OWING)
        assertTrue(state().isLastScanFailed)
        listOf(1, 2, 4, 8, 10, 10).forEachIndexed { index, wait ->
            assertEquals(index + 1, count("scan"))
            advance(wait.minutes - 1.seconds)
            assertEquals(index + 1, count("scan"))
            advance(1.seconds)
        }
        assertEquals(7, count("scan"))
    }

    @Test
    fun `the front, the network and somebody who waits start a failed scan again at once`() = starterTest {
        onScan = { throw IllegalStateException("server") }
        givenStarted(OWING)
        assertEquals(1, count("scan"))

        foreground.set(false)
        advance(2.seconds)
        foreground.set(true)
        settle()
        assertEquals(2, count("scan"))

        network.value = ConnectivityState.DISCONNECTED
        settle()
        network.value = ConnectivityState.CONNECTED
        settle()
        assertEquals(3, count("scan"))

        sut.scanSoon()
        settle()
        assertEquals(4, count("scan"))
        assertEquals("sync", calls[calls.lastIndexOf("scan") - 1])
    }

    @Test
    fun `a scan that leaves the same account owing waits, one with a new account runs again at once`() = starterTest {
        onScan = { true }
        givenStarted(OWING)
        advance(59.seconds)
        assertEquals(1, count("scan"))

        val hold = Hold().also { scanHold = it }
        advance(1.seconds)
        assertEquals(2, count("scan"))
        sut.scanSoon()
        settle()
        scanHold = null
        onScan = {
            facts = DONE
            true
        }
        // The one that runs answers "still owed"
        whenever { wallet.facts() }.thenAnswer { if (count("scan") > 2) DONE else OWING.copy(completeOnce = true) }
        hold.release()
        settle()
        assertEquals(3, count("scan"))
    }

    @Test
    fun `a scan a server change ended starts again after the next sync`() = starterTest {
        var isFirst = true
        onScan = {
            if (isFirst) {
                isFirst = false
                throw OnchainWalletException.SyncSuperseded()
            }
            facts = DONE
            true
        }
        givenStarted(OWING)
        assertEquals(listOf("open", "sync", "scan", "sync", "scan", "sync"), calls)
    }

    @Test
    fun `a scan that could not begin is tried a second later`() = starterTest {
        var isFirst = true
        onScan = {
            if (isFirst) {
                isFirst = false
                false
            } else {
                facts = DONE
                true
            }
        }
        givenStarted(OWING)
        assertEquals(1, count("scan"))
        advance(1.seconds)
        assertEquals(2, count("scan"))
    }

    @Test
    fun `a screen holds the scan back for 10 minutes in all`() = starterTest {
        val first = sut.holdScan(OnchainScanHold.RECEIVE_ADDRESS)
        givenStarted(OWING)
        advance(6.minutes)
        assertEquals(0, count("scan"))
        assertTrue(count("sync") > 30)

        // Nothing counts while nothing is owed
        facts = DONE
        advance(20.minutes)
        facts = OWING.copy(completeOnce = true)
        advance(3.minutes)
        assertEquals(0, count("scan"))
        first.close()
        sut.holdScan(OnchainScanHold.OFFERED_CANCEL)
        settle()
        assertEquals(0, count("scan"))

        advance(2.minutes)
        assertEquals(1, count("scan"))
    }

    @Test
    fun `the receive screen holds nothing back on a restored wallet, an offered cancel does`() = starterTest {
        sut.holdScan(OnchainScanHold.RECEIVE_ADDRESS)
        val cancel = sut.holdScan(OnchainScanHold.OFFERED_CANCEL)
        givenStarted(OWING.copy(completeOnce = true, isRestored = true))
        advance(5.seconds)
        assertEquals(0, count("scan"))

        cancel.close()
        settle()

        assertEquals(1, count("scan"))
    }

    @Test
    fun `the scan starts when the screen is left`() = starterTest {
        val hold = sut.holdScan(OnchainScanHold.RECEIVE_ADDRESS)
        givenStarted(OWING)
        advance(5.seconds)
        assertEquals(0, count("scan"))
        hold.close()
        settle()
        assertEquals(1, count("scan"))
    }

    @Test
    fun `a sync and a scan that succeeded end a round, one that failed or could not begin does not`() = starterTest {
        val told = mutableListOf<OnchainReadinessState>()
        backgroundScope.launch { sut.rounds.collect { told += state() } }
        syncError = IllegalStateException("offline")
        givenStarted(OWING)
        assertEquals(1, count("sync"))
        assertEquals(0, told.size)
        assertTrue(state().isLastSyncFailed)

        syncError = null
        onScan = { false }
        advance(1.seconds)
        assertEquals(listOf(2, 1), listOf(count("sync"), count("scan")))
        assertEquals(1, told.size)
        assertTrue(told.last().syncedOnce)

        onScan = { throw IllegalStateException("server") }
        advance(1.seconds)
        assertEquals(2, count("scan"))
        assertEquals(count("sync") - 1, told.size)

        // No sync ends a round from here on, so the one that knows the scan is its own
        onScan = {
            facts = DONE
            syncError = IllegalStateException("offline")
            true
        }
        advance(1.minutes)
        assertEquals(3, count("scan"))
        assertEquals(1, told.count { !it.scanOwed })
    }

    @Test
    fun `a sync looks for paid indexes, and neither its caller nor the next sync waits for that`() = starterTest {
        val hold = Hold()
        whenever { wallet.recordPaidIndexes() }.doSuspendableAnswer { hold.pass() }
        givenStarted()
        verify(wallet).recordPaidIndexes()
        val syncs = count("sync")
        assertTrue(sut.sync(OnchainSyncReason.RETRY).isSuccess)
        assertEquals(syncs + 1, count("sync"))

        syncError = IllegalStateException("offline")
        assertTrue(sut.sync(OnchainSyncReason.RETRY).isFailure)
        verify(wallet, times(2)).recordPaidIndexes()
        hold.release()
    }

    @Test
    fun `an offered cancel holds nothing back while the wallet catches up`() = starterTest {
        sut.holdScan(OnchainScanHold.OFFERED_CANCEL)
        whenever { wallet.sync() }.doSuspendableAnswer { calls += "sync" }
        givenStarted(OWING.copy(importOwed = true))
        assertEquals(1, count("scan"))
    }

    // endregion

    // region server

    @Test
    fun `an open wallet on another server moves to the one the settings name, instead of a sync`() = starterTest {
        server = "tcp://old:50001"
        givenStarted()

        assertEquals(settings.value.electrumServer, server)
        assertEquals(1, count("server"))
        assertEquals(0, count("sync"))
        advance(10.seconds)
        assertEquals(1, count("sync"))
    }

    @Test
    fun `while a server change is owed nothing syncs with the other one, whoever asks`() = starterTest {
        givenStarted()
        calls.clear()
        repeat(20) { serverErrors += IllegalStateException("offline") }
        settings.update { it.copy(electrumServer = "tcp://new:50001") }
        sut.compareServer()
        settle()
        assertEquals(1, count("server"))

        assertTrue(sut.sync(OnchainSyncReason.PULL_TO_REFRESH).isFailure)
        assertTrue(sut.retry().isFailure)
        foreground.set(false)
        advance(5.seconds)
        foreground.set(true)
        settle()
        network.value = ConnectivityState.DISCONNECTED
        settle()
        network.value = ConnectivityState.CONNECTED
        settle()
        assertEquals(0, count("sync"))
        assertTrue(count("server") >= 5)
        assertTrue(state().isLastSyncFailed)

        serverErrors.clear()
        assertTrue(sut.sync(OnchainSyncReason.PULL_TO_REFRESH).isSuccess)
        assertEquals("tcp://new:50001", server)
        assertFalse(state().isLastSyncFailed)
    }

    @Test
    fun `a change of the server by the user moves the wallet, then the node, and nothing sets it back`() = starterTest {
        givenStarted()
        calls.clear()
        val hold = Hold()
        val change = async {
            sut.changeServer("tcp://new:50001") {
                calls += "node"
                hold.pass()
                settings.update { it.copy(electrumServer = "tcp://new:50001") }
                Result.success(Unit)
            }
        }
        settle()
        sut.compareServer()
        advance(30.seconds)
        assertEquals(listOf("server", "node"), calls.filter { it != "sync" })
        assertEquals("tcp://new:50001", server)

        hold.release()
        assertTrue(change.await().isSuccess)
        settle()
        assertEquals(1, count("server"))
    }

    @Test
    fun `a wallet that cannot reach the new server leaves the node alone`() = starterTest {
        givenStarted()
        val before = server
        serverErrors += IllegalStateException("unreachable")
        val result = sut.changeServer("tcp://new:50001") { error("the node must not change") }
        settle()
        assertTrue(result.isFailure)
        assertEquals(before, server)
    }

    @Test
    fun `a change the node refuses or the user leaves takes the wallet back`() = starterTest {
        givenStarted()
        val before = server
        assertTrue(sut.changeServer("tcp://new:50001") { Result.failure(IllegalStateException("node")) }.isFailure)
        settle()
        assertEquals(before, server)

        val hold = Hold()
        val left = launch {
            sut.changeServer("tcp://new:50001") {
                hold.pass()
                Result.success(Unit)
            }
        }
        settle()
        assertEquals("tcp://new:50001", server)
        left.cancelAndJoin()
        settle()
        assertEquals(before, server)
    }

    @Test
    fun `a closed wallet does not hold a change of the server up`() = starterTest {
        openErrors += OnchainWalletOpenError.AppUpdateRequired(IllegalStateException("newer"))
        givenStarted()
        var hasFollowed = false
        assertTrue(sut.changeServer("tcp://new:50001") { Result.success(Unit).also { hasFollowed = true } }.isSuccess)
        assertTrue(hasFollowed)
        assertEquals(0, count("server"))
    }

    @Test
    fun `a server the settings name during a scan is set at once`() = starterTest {
        val hold = Hold().also { scanHold = it }
        givenStarted(OWING)
        assertTrue(state().isScanRunning)
        settings.update { it.copy(electrumServer = "tcp://new:50001") }
        sut.compareServer()
        settle()
        assertEquals("tcp://new:50001", server)
        hold.release()
    }

    // endregion

    // region sessions

    @Test
    fun `the recovery mode closes the wallet, and nothing opens it before the mode ends`() = starterTest {
        givenStarted()
        calls.clear()
        recoveryMode.value = true
        settle()
        assertEquals(listOf("stop"), calls)
        assertEquals(OnchainReadinessState.NOT_OPENED, state())

        sut.ensureOpen()
        readiness.requestOpen()
        assertTrue(sut.retry().isFailure)
        assertTrue(sut.sync(OnchainSyncReason.PULL_TO_REFRESH).isFailure)
        foreground.set(false)
        advance(5.seconds)
        foreground.set(true)
        advance(5.minutes)
        assertEquals(listOf("stop"), calls)

        recoveryMode.value = false
        settle()
        assertEquals(1, count("open"))
        assertTrue(state().canSend)
    }

    @Test
    fun `an open that fails after its wallet was wiped is not told and not tried again`() = starterTest {
        val hold = Hold().also { openHold = it }
        openErrors += IllegalStateException("late")
        givenStarted()
        sut.setWiping(true)
        setWalletExists(false)
        settle()
        hold.release()
        settle()
        sut.setWiping(false)
        advance(4.seconds)
        assertEquals(1, count("open"))
        assertEquals(OnchainReadinessState.NOT_OPENED, state())

        openHold = null
        setWalletExists(true)
        settle()
        assertEquals(2, count("open"))
        assertTrue(state().canSend)
    }

    @Test
    fun `the end of a wipe opens no wallet whose seed is gone, also before the state says so`() = starterTest {
        givenStarted()
        calls.clear()
        sut.setWiping(true)
        openIndex = null
        isSeedThere = false
        sut.setWiping(false)
        settle()

        assertEquals(emptyList(), calls)
        assertEquals(OnchainReadinessState.NOT_OPENED, state())
    }

    @Test
    fun `a wipe that gives up leaves sends possible`() = starterTest {
        givenStarted()
        sut.setWiping(true)
        settle()
        assertTrue(state().canSend)
        sut.setWiping(false)
        settle()
        assertTrue(state().canSend)
        assertEquals(1, count("open"))
    }

    @Test
    fun `a wipe that gives up takes the wallet back to the address types of the settings`() = starterTest {
        givenStarted()
        sut.setWiping(true)
        // A change of the type that the wipe overtook before it was saved
        types.add(0, AddressType.P2TR)
        settle()
        assertEquals(AddressType.P2TR, types.first())

        sut.setWiping(false)
        settle()

        assertEquals(AddressType.P2WPKH, types.first())
    }

    @Test
    fun `a restore that is still pending is no fault of the wallet`() = starterTest {
        openErrors += WalletBackupRestorePendingError()
        givenStarted()
        assertFalse(state().phase is OnchainWalletPhase.Unavailable)
        advance(1.seconds)
        assertEquals(2, count("open"))
        assertTrue(state().canSend)
    }

    // endregion

    // region own transactions and what is loaded late

    @Test
    fun `a sync counts as slow after 5 seconds and until it ends, also when it fails`() = starterTest {
        givenStarted()
        val hold = Hold()
        whenever { wallet.sync() }.doSuspendableAnswer {
            hold.pass()
            error("no server")
        }
        val syncing = async { sut.sync(OnchainSyncReason.PULL_TO_REFRESH) }
        advance(4.seconds)
        assertFalse(state().isSyncSlow)
        advance(1.seconds)
        assertTrue(state().isSyncSlow)

        hold.release()
        settle()
        assertTrue(syncing.await().isFailure)
        assertFalse(state().isSyncSlow)
        advance(5.seconds)
        assertFalse(state().isSyncSlow)
    }

    @Test
    fun `after an own transaction its events are applied and a sync is asked for, also when they fail`() = starterTest {
        givenStarted()
        val syncs = count("sync")
        sut.afterOwnTransaction()
        verify(wallet).drainEvents()
        settle()
        assertEquals(syncs + 1, count("sync"))

        whenever { wallet.drainEvents() }.thenThrow(IllegalStateException("store"))
        sut.afterOwnTransaction()
        settle()
        assertEquals(syncs + 2, count("sync"))
    }

    @Test
    fun `a send waits 5 seconds at most for its events`() = starterTest {
        givenStarted()
        val hold = Hold()
        whenever { wallet.drainEvents() }.doSuspendableAnswer {
            hold.pass()
            OnchainEventDrainResult()
        }
        val waiting = async { sut.afterOwnTransaction() }
        advance(4.seconds)
        assertTrue(waiting.isActive)
        advance(1.seconds)
        assertFalse(waiting.isActive)
        hold.release()
    }

    @Test
    fun `withdrawals Spark tells of are marked, and an empty list asks nothing`() = starterTest {
        whenever { sparkRepo.knownWithdrawalTxids() }.thenReturn(setOf("known", "listed"))
        givenStarted()
        verify(wallet, never()).markSparkWithdrawals(any())
        val withdrawal = mock<SparkWithdrawal> { on { txid } doReturn "listed" }
        spark.update { it.copy(withdrawals = persistentListOf(withdrawal)) }
        settle()
        verify(wallet).markSparkWithdrawals(setOf("known", "listed"))
    }

    @Test
    fun `a mark of Spark withdrawals that failed is tried again, and not for ever`() = starterTest {
        whenever { sparkRepo.knownWithdrawalTxids() }.thenReturn(setOf("listed"))
        givenStarted()
        var marks = 0
        var failures = 2
        whenever { wallet.markSparkWithdrawals(any()) }.thenAnswer {
            marks++
            if (failures-- > 0) error("busy")
            Unit
        }
        val withdrawal = mock<SparkWithdrawal> { on { txid } doReturn "listed" }
        spark.update { it.copy(withdrawals = persistentListOf(withdrawal)) }
        advance(5.minutes)
        assertEquals(3, marks)

        failures = Int.MAX_VALUE
        val another = mock<SparkWithdrawal> { on { txid } doReturn "another" }
        spark.update { it.copy(withdrawals = persistentListOf(another)) }
        advance(5.minutes)
        assertEquals(9, marks)
    }

    @Test
    fun `the watch-only work is asked for only when something is owed`() = starterTest {
        whenever { watchOnlyAccountRepo.needsReconciliation() }.thenReturn(false)
        givenStarted()
        verify(watchOnlyAccountsWork, never()).schedule()
        whenever { watchOnlyAccountRepo.needsReconciliation() }.thenReturn(true)
        sut.reconcileWithSettings()
        verify(watchOnlyAccountsWork).schedule()
    }

    @Test
    fun `the history is complete only when the wallet itself says so now`() = starterTest {
        givenStarted()
        assertTrue(sut.isHistoryComplete())
        facts = DONE.copy(scanOwed = true)
        assertTrue(state().isHistoryComplete)
        assertFalse(sut.isHistoryComplete())
        openIndex = null
        assertFalse(sut.isHistoryComplete())
    }

    // endregion

    @Test
    fun `nothing is opened and nothing is known of the wallet as long as nobody starts it`() = starterTest {
        setWalletExists(true)
        foreground.set(true)
        sut.setWiping(true)
        advance(1.minutes)
        // A wipe that failed leaves the wallet there
        sut.setWiping(false)
        advance(5.minutes)
        assertEquals(emptyList(), calls)
        assertEquals(OnchainReadinessState.NOT_OPENED, state())
    }
}
