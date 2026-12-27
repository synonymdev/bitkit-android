package to.bitkit.onchain

import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.OnchainWalletException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.WatchOnlyAccountStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.ConnectivityRepo
import to.bitkit.repositories.ConnectivityState
import to.bitkit.repositories.WalletRepo
import to.bitkit.repositories.WalletState
import to.bitkit.services.AppForeground
import to.bitkit.services.MigrationService
import to.bitkit.services.NodeServiceFgState
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.ServiceError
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
    private val types = mutableListOf(AddressType.P2WPKH)
    private val watched = mutableListOf<OnchainAccount>()

    private val wallet = mock<OnchainWalletService>()
    private val walletState = MutableStateFlow(WalletState())
    private val walletRepo = mock<WalletRepo> { on { walletState } doReturn this@OnchainWalletStarterTest.walletState }
    private val restoring = MutableStateFlow(false)
    private val restoringRemote = MutableStateFlow(false)
    private val backupRepo = mock<BackupRepo> { on { restoreInProgress } doReturn restoring }
    private val migrationService = mock<MigrationService> {
        on { isRestoringFromRNRemoteBackup } doReturn restoringRemote
    }
    private val network = MutableStateFlow(ConnectivityState.CONNECTED)
    private val connectivityRepo = mock<ConnectivityRepo> { on { isOnline } doReturn network }
    private val foreground = AppForeground()
    private val nodeService = NodeServiceFgState()
    private val keychain = mock<Keychain>()
    private val settings = MutableStateFlow(SettingsData(addressTypesToMonitor = listOf("nativeSegwit")))
    private val settingsStore = mock<SettingsStore> { on { data } doReturn settings }
    private val watchOnlyAccountStore = mock<WatchOnlyAccountStore>()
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
            backupRepo = { backupRepo },
            migrationService = { migrationService },
            connectivityRepo = connectivityRepo,
            appForeground = foreground,
            nodeServiceFgState = nodeService,
            keychain = keychain,
            settingsStore = settingsStore,
            watchOnlyAccountStore = watchOnlyAccountStore,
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
            syncError?.let { error -> throw error }
            facts = facts.copy(syncedOnce = true, completeOnce = !facts.importOwed, syncOwed = false)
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
        assertEquals(OnchainWalletPhase.Ready, state().phase, "a wipe is no fault of the wallet")

        // A wipe that failed leaves the wallet there
        sut.setWiping(false)
        settle()
        assertEquals(0, openIndex)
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
    fun `an open waits for a remote React Native restore to its end, and not for the node that comes after it`() =
        starterTest {
            restoring.value = true
            restoringRemote.value = true
            givenStarted()
            advance(5.minutes)
            assertEquals(0, count("open"))

            // The flag of this restore stays until the node runs, and the node starts after the open
            restoring.value = false
            settle()

            assertTrue(restoringRemote.value)
            assertEquals(1, count("open"))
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
    fun `an offered cancel holds nothing back while the wallet catches up`() = starterTest {
        sut.holdScan(OnchainScanHold.OFFERED_CANCEL)
        whenever { wallet.sync() }.doSuspendableAnswer { calls += "sync" }
        givenStarted(OWING.copy(importOwed = true))
        assertEquals(1, count("scan"))
    }

    // endregion

    @Test
    fun `nothing is opened and the wallet reads as ready as long as nobody starts it`() = starterTest {
        setWalletExists(true)
        foreground.set(true)
        sut.setWiping(true)
        advance(1.minutes)
        // A wipe that failed leaves the wallet there
        sut.setWiping(false)
        advance(5.minutes)
        assertEquals(emptyList(), calls)
        assertEquals(OnchainWalletPhase.Ready, state().phase)
        assertFalse(state().isSyncing)
        assertNull(state().lastSyncAt)
    }
}
