package to.bitkit.repositories

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.WatchLinkData
import to.bitkit.data.WatchLinkStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.models.QuickPayLedger
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.InMemoryDataStore
import to.bitkit.wearlink.AttestationFailure
import to.bitkit.wearlink.Handshake
import to.bitkit.wearlink.InvoicesDoc
import to.bitkit.wearlink.LinkError
import to.bitkit.wearlink.LinkGuards
import to.bitkit.wearlink.LinkNode
import to.bitkit.wearlink.LinkPaths
import to.bitkit.wearlink.LinkRole
import to.bitkit.wearlink.LinkTransport
import to.bitkit.wearlink.OpenSend
import to.bitkit.wearlink.PairingState
import to.bitkit.wearlink.PairingThrottle
import to.bitkit.wearlink.PayRequestDoc
import to.bitkit.wearlink.PayResult
import to.bitkit.wearlink.PeerInvoice
import to.bitkit.wearlink.QuickPayDoc
import to.bitkit.wearlink.Removal
import to.bitkit.wearlink.SeedPayload
import to.bitkit.wearlink.SeedStoreResult
import to.bitkit.wearlink.SettingsDoc
import to.bitkit.wearlink.WalletLink
import to.bitkit.wearlink.WatchInfo
import to.bitkit.wearlink.WatchLink
import to.bitkit.wearlink.WatchLinkListener
import to.bitkit.wearlink.WatchPairing
import to.bitkit.wearlink.WatchPairingEnv
import to.bitkit.wearlink.testing.FakeLinkNetwork
import to.bitkit.wearlink.testing.InMemoryLinkKeyStore
import to.bitkit.wearlink.testing.InMemoryRecordStore
import to.bitkit.wearlink.testing.SoftwareAgreementKey
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * The phone's link repository against the real protocol, with the watch's side played by `:wearlink`'s own watch
 * classes over the in-process carrier.
 */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTime::class)
class WatchLinkRepoTest : BaseUnitTest(StandardTestDispatcher()) {
    private companion object {
        const val APP_ID = "to.bitkit.dev"
        const val NOW = 1_800_000_000_000L
        const val MNEMONIC = "abandon abandon about"
        const val PASSPHRASE = "pass"
        const val INVOICE = "lnbcrt10u1pexample"
        val HASH = "ab".repeat(32)
        val OWN_HASH = "cd".repeat(32)

        /** The network name of this build, as `Env.network` gives it. */
        const val NETWORK = "REGTEST"

        fun toSeed(mnemonic: String, passphrase: String?) = "$mnemonic|${passphrase.orEmpty()}".encodeToByteArray()
    }

    private val phoneKeys = InMemoryLinkKeyStore()
    private val watchKeys = InMemoryLinkKeyStore()
    private val watchStore = InMemoryRecordStore()
    private val keychain = mock<Keychain>()
    private val settingsStore = mock<SettingsStore>()
    private val settings =
        MutableStateFlow(SettingsData(isQuickPayEnabled = true, quickPayAmount = 10, isPinEnabled = true))

    /** What reading Google's status list gives, and how often it was read. */
    private var statusList: suspend () -> String = { """{"entries":{}}""" }
    private var statusReads = 0

    /** What following the connected watches fails with, when set. */
    private var nodeChangesFailure: Throwable? = null

    /** Holds the phone's search for the watch until completed, as the Data Layer's query takes its time. */
    private var nodesGate: CompletableDeferred<Unit>? = null
    private val appliedSettings = mutableListOf<SettingsDoc>()
    private val cacheStore = CacheStore(InMemoryDataStore(AppCacheData()))

    /** What the watch received of the phone's guard documents. */
    private val watchGot = object {
        var invoices: List<PeerInvoice>? = null
        var quickPay: QuickPayDoc? = null
        var sends: List<OpenSend>? = null
    }

    /** The payment requests the watch was handed, and what it answers. */
    private val payRequests = mutableListOf<PayRequestDoc>()
    private var payAnswer = PayResult.Received
    private val storedSeeds = mutableListOf<SeedPayload>()
    private var erases = 0
    private var nowMs = NOW
    private val clock = object : Clock {
        override fun now(): Instant = Instant.fromEpochMilliseconds(nowMs)
    }

    /** Whether the watch holds the phone's wallet; without one it is sent the seed. */
    private var hasWatchWallet = true

    private lateinit var network: FakeLinkNetwork
    private lateinit var linkData: InMemoryDataStore<WatchLinkData>
    private lateinit var store: WatchLinkStore
    private lateinit var watchLink: WatchLink
    private lateinit var sut: WatchLinkRepo

    private fun TestScope.setUp(isUnverifiedTransferAllowed: Boolean = true) {
        network = FakeLinkNetwork(backgroundScope)
        linkData = InMemoryDataStore(WatchLinkData())
        store = WatchLinkStore(linkData)
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(MNEMONIC)
        whenever(keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)).thenReturn(PASSPHRASE)
        whenever(settingsStore.data).thenReturn(settings)
        watchLink = WatchLink(
            transport = network.watch,
            keys = watchKeys,
            store = watchStore,
            listener = object : WatchLinkListener {
                override suspend fun applySettings(settings: SettingsDoc) {
                    appliedSettings += settings
                }

                override suspend fun prepareErase() = Unit

                override suspend fun erase() {
                    erases++
                }

                override suspend fun onUnpaired() = Unit

                override suspend fun applyInvoices(invoices: List<PeerInvoice>) = run { watchGot.invoices = invoices }

                override suspend fun applyQuickPay(quickPay: QuickPayDoc) = run { watchGot.quickPay = quickPay }

                override suspend fun applySends(sends: List<OpenSend>) = run { watchGot.sends = sends }

                override suspend fun clearPeerState() = Unit

                override fun onPhonePaired() = Unit

                override suspend fun onPayRequest(request: PayRequestDoc): PayResult {
                    payRequests += request
                    return payAnswer
                }
            },
            info = { WatchInfo("1.0", isLockSet = false) },
            nowMs = { nowMs },
        )
        network.watch.attach { packet -> runCatching { watchLink.onPacket(packet) } }
        sut = WatchLinkRepo(
            ioDispatcher = testDispatcher,
            transport = object : LinkTransport by network.phone {
                override suspend fun nodes(): List<LinkNode> {
                    nodesGate?.await()
                    return network.phone.nodes()
                }

                override val nodeChanges: Flow<Unit> = flow {
                    nodeChangesFailure?.let { throw it }
                    emitAll(network.phone.nodeChanges)
                }
            },
            keys = phoneKeys,
            store = store,
            keychain = keychain,
            settingsStore = settingsStore,
            cacheStore = cacheStore,
            clock = clock,
            appId = APP_ID,
            signingDigests = { setOf("00") },
            isUnverifiedTransferAllowed = isUnverifiedTransferAllowed,
            toSeed = ::toSeed,
            fetchStatusList = {
                statusReads++
                statusList().encodeToByteArray()
            },
        )
    }

    private fun watchSession() = WatchPairing(network.watch, watchLink.pairingPackets, watchEnv)

    private suspend fun awaitCode(): String {
        val status = sut.pairing.first { (it as? WatchPairingStatus.Running)?.state is PairingState.Code }
        return ((status as WatchPairingStatus.Running).state as PairingState.Code).code
    }

    private suspend fun WatchPairing.confirmShown() =
        confirm((state.first { it is PairingState.Code } as PairingState.Code).code)

    private val watchEnv = object : WatchPairingEnv {
        override val appId = APP_ID
        override val name = "Pixel Watch"
        override val agreementKey = SoftwareAgreementKey()
        override val keys = watchKeys

        override suspend fun watchId() = ByteArray(Handshake.ID_BYTES) { 2 }

        override suspend fun isLockSet() = false

        override suspend fun walletSecret() =
            if (hasWatchWallet) WalletLink.secret(toSeed(MNEMONIC, PASSPHRASE), NETWORK) else null

        override suspend fun storeSeed(seed: SeedPayload): SeedStoreResult {
            storedSeeds += seed
            return SeedStoreResult.Stored(WalletLink.secret(toSeed(seed.mnemonic, seed.passphrase), seed.network))
        }
    }

    /** Runs a pairing from the repository against a watch, confirming on both sides. */
    private suspend fun TestScope.pair(isAuthenticated: Boolean = true, nodeId: String? = null): WatchPairingStatus {
        val session = watchSession()
        val watch = async { runCatching { session.run() } }
        sut.startPairing(nodeId)
        val confirming = async {
            session.confirmShown()
            sut.confirmPairing(awaitCode(), isAuthenticated)
        }
        val result = watch.await()
        confirming.cancel()
        runCurrent()
        result.onSuccess { watchLink.onPaired(it) }
        runCurrent()
        return sut.pairing.value
    }

    private fun failure(status: WatchPairingStatus) = (status as WatchPairingStatus.Failed).error

    @Test
    fun `a watch that holds this wallet pairs without the recovery phrase being sent`() = test {
        setUp()

        assertEquals(WatchPairingStatus.Paired, pair())

        val record = assertNotNull(store.load())
        assertEquals("Pixel Watch", record.peerName)
        assertFalse(record.isSeedTransferred)
        assertTrue(storedSeeds.isEmpty())
    }

    @Test
    fun `pairing pushes the phone's settings to the watch at once`() = test {
        setUp()

        pair()

        val applied = appliedSettings.single()
        assertEquals(true, applied.isQuickPayEnabled)
        assertEquals(10, applied.quickPayAmount)
        assertEquals("USD", applied.selectedCurrency)
        assertTrue(applied.changedAtMs >= NOW)
        assertTrue(assertNotNull(store.load()).isSettingsUpToDate)
    }

    @Test
    fun `turning QuickPay off on the phone reaches the paired watch`() = test {
        setUp()
        pair()
        nowMs += 5_000

        settings.update { it.copy(isQuickPayEnabled = false) }
        runCurrent()

        assertEquals(listOf(true, false), appliedSettings.map { it.isQuickPayEnabled })
        assertEquals(NOW + 5_000, appliedSettings.last().changedAtMs)
    }

    @Test
    fun `the watch's own quickpay limits are pushed with the settings`() = test {
        setUp()
        pair()
        nowMs += 5_000

        settings.update { it.copy(isWatchQuickPayEnabled = true, watchQuickPayAmount = 1) }
        runCurrent()
        settings.update { it.copy(watchQuickPayDailyLimitMultiplier = 3) }
        runCurrent()

        assertEquals(listOf(false, true, true), appliedSettings.map { it.isWatchQuickPayEnabled })
        assertEquals(5, appliedSettings.first().watchQuickPayAmount)
        assertEquals(1, appliedSettings.last().watchQuickPayAmount)
        assertEquals(3, appliedSettings.last().watchQuickPayDailyLimitMultiplier)
    }

    @Test
    fun `the watch's spend today is what it said for the phone's day, and nothing without a pairing`() = test {
        setUp()
        assertNull(sut.watchSpentTodayCents.first())
        pair()
        assertEquals(0L, sut.watchSpentTodayCents.first())
        val today = clock.now().toLocalDateTime(TimeZone.currentSystemDefault()).date.toString()

        watchLink.publishQuickPay(QuickPayDoc(today, 250))
        runCurrent()
        assertEquals(250L, sut.watchSpentTodayCents.first())

        watchLink.publishQuickPay(QuickPayDoc("2000-01-01", 900))
        runCurrent()
        assertEquals(0L, sut.watchSpentTodayCents.first())
    }

    @Test
    fun `a setting the watch does not adopt is not pushed`() = test {
        setUp()
        pair()

        settings.update { it.copy(hideBalance = true) }
        runCurrent()

        assertEquals(1, appliedSettings.size)
    }

    @Test
    fun `a change made while the watch is away shows as not on the watch until it returns`() = test {
        setUp()
        pair()
        network.isConnected = false

        settings.update { it.copy(isQuickPayEnabled = false) }
        runCurrent()
        assertFalse(assertNotNull(store.load()).isSettingsUpToDate)

        network.reconnect()
        runCurrent()

        assertEquals(false, appliedSettings.last().isQuickPayEnabled)
        assertTrue(assertNotNull(store.load()).isSettingsUpToDate)
    }

    @Test
    fun `nothing is pushed without a pairing`() = test {
        setUp()

        settings.update { it.copy(isQuickPayEnabled = false) }
        runCurrent()

        assertTrue(network.sent.isEmpty())
    }

    @Test
    fun `a watch without a wallet is sent the phrase from the keychain after an authenticated confirmation`() = test {
        hasWatchWallet = false
        setUp()

        assertEquals(WatchPairingStatus.Paired, pair())

        val seed = storedSeeds.single()
        assertEquals(MNEMONIC, seed.mnemonic)
        assertEquals(PASSPHRASE, seed.passphrase)
        assertEquals(NETWORK, seed.network)
        assertTrue(assertNotNull(store.load()).isSeedTransferred)
        assertNull(assertNotNull(store.load()).keyLevel)
    }

    @Test
    fun `a confirmation without the phone's authentication sends no phrase`() = test {
        hasWatchWallet = false
        setUp()

        assertIs<LinkError.NotAuthorized>(failure(pair(isAuthenticated = false)))

        assertTrue(storedSeeds.isEmpty())
        assertNull(store.load())
    }

    @Test
    fun `a build that requires attestation refuses to send the phrase to an unattested watch`() = test {
        hasWatchWallet = false
        setUp(isUnverifiedTransferAllowed = false)

        val error = assertIs<LinkError.AttestationFailed>(failure(pair()))

        assertEquals(AttestationFailure.NoChain, error.failure)
        assertTrue(storedSeeds.isEmpty())
        assertNull(store.load())
    }

    @Test
    fun `unfinished transfers are counted in the store and lock the next one out`() = test {
        hasWatchWallet = false
        setUp()
        repeat(PairingThrottle.MAX_ATTEMPTS) { pair(isAuthenticated = false) }

        assertIs<LinkError.Throttled>(failure(pair()))
        assertEquals(PairingThrottle.MAX_ATTEMPTS, store.throttle.load().attempts)
        assertTrue(storedSeeds.isEmpty())
    }

    @Test
    fun `no connected watch with bitkit nearby fails the pairing`() = test {
        setUp()
        network.isWatchNearby = false

        sut.startPairing()
        runCurrent()

        assertIs<WatchLinkError.NoWatch>(failure(sut.pairing.value))
    }

    @Test
    fun `a phone without a PIN sends no phrase, and says a PIN is needed`() = test {
        hasWatchWallet = false
        setUp()
        settings.update { it.copy(isPinEnabled = false) }

        assertIs<LinkError.PinRequired>(failure(pair()))

        assertTrue(storedSeeds.isEmpty())
        assertTrue(network.sent.none { it.path == LinkPaths.REVEAL || it.path == LinkPaths.SEED })
        verify(keychain, never()).loadString(Keychain.Key.BIP39_MNEMONIC.name)
        assertNull(store.load())
    }

    @Test
    fun `a phone without a PIN pairs with a watch that holds its wallet, and pushes its settings`() = test {
        setUp()
        settings.update { it.copy(isPinEnabled = false) }

        assertEquals(WatchPairingStatus.Paired, pair(isAuthenticated = false))

        assertTrue(storedSeeds.isEmpty())
        assertEquals(1, appliedSettings.size)
    }

    @Test
    fun `a check claimed on a phone whose PIN is gone sends no phrase`() = test {
        // The PIN is removed after the code came up: nothing was there to check, whatever the caller says.
        hasWatchWallet = false
        setUp()
        val session = watchSession()
        val watch = async { runCatching { session.run() } }
        sut.startPairing()
        val code = awaitCode()
        settings.update { it.copy(isPinEnabled = false) }

        session.confirmShown()
        sut.confirmPairing(code, isAuthenticated = true)
        watch.await()
        runCurrent()

        assertIs<LinkError.NotAuthorized>(failure(sut.pairing.value))
        assertTrue(storedSeeds.isEmpty())
    }

    @Test
    fun `the status list is not read for a watch whose key was not verified`() = test {
        hasWatchWallet = false
        setUp()

        assertEquals(WatchPairingStatus.Paired, pair())

        assertEquals(0, statusReads)
    }

    // region cancel

    @Test
    fun `a cancel before the watch was found starts no ceremony and opens nothing on the watch`() = test {
        hasWatchWallet = false
        setUp()
        nodesGate = CompletableDeferred()
        sut.startPairing()
        runCurrent()
        assertEquals(WatchPairingStatus.Running(PairingState.Connecting), sut.pairing.value)

        sut.cancelPairing()
        nodesGate?.complete(Unit)
        runCurrent()

        assertEquals(WatchPairingStatus.Idle, sut.pairing.value)
        assertTrue(network.opened.isEmpty())
        assertTrue(network.sent.isEmpty())
        assertEquals(0, store.throttle.load().attempts)
    }

    @Test
    fun `a cancel that overtakes the start of a pairing leaves the next one free to run`() = test {
        setUp()
        sut.startPairing()
        sut.cancelPairing()
        runCurrent()

        assertEquals(WatchPairingStatus.Idle, sut.pairing.value)
        assertTrue(network.opened.isEmpty())

        val session = watchSession()
        val watch = async { runCatching { session.run() } }
        sut.startPairing()
        awaitCode()
        sut.cancelPairing()
        watch.await()
    }

    @Test
    fun `a confirmation of another code than the one that shows confirms nothing`() = test {
        hasWatchWallet = false
        setUp()
        val session = watchSession()
        val watch = async { runCatching { session.run() } }
        sut.startPairing()
        val code = awaitCode()
        session.confirmShown()

        sut.confirmPairing(if (code == "000000") "000001" else "000000", isAuthenticated = true)
        runCurrent()

        val shown = (sut.pairing.value as WatchPairingStatus.Running).state as PairingState.Code
        assertFalse(shown.isConfirmed)
        assertTrue(storedSeeds.isEmpty())
        sut.cancelPairing()
        watch.await()
    }

    @Test
    fun `a cancel while the phone waits for the watch to answer ends the pairing`() = test {
        setUp()
        sut.startPairing()
        runCurrent()
        assertTrue(network.sent.any { it.path == LinkPaths.HELLO })

        sut.cancelPairing()
        runCurrent()

        assertIs<LinkError.Cancelled>(failure(sut.pairing.value))
        assertEquals(LinkPaths.ABORT, network.sent.last().path)
    }

    @Test
    fun `a cancel at the code ends both sides and sends no phrase`() = test {
        hasWatchWallet = false
        setUp()
        val session = watchSession()
        val watch = async { runCatching { session.run() } }
        sut.startPairing()
        awaitCode()

        sut.cancelPairing()

        assertIs<LinkError.PeerAborted>(watch.await().exceptionOrNull())
        runCurrent()
        assertIs<LinkError.Cancelled>(failure(sut.pairing.value))
        assertTrue(storedSeeds.isEmpty())
        assertNull(store.load())
    }

    @Test
    fun `a cancel after the phone's user confirmed, while the watch has not, sends no phrase`() = test {
        hasWatchWallet = false
        setUp()
        val session = watchSession()
        val watch = async { runCatching { session.run() } }
        sut.startPairing()
        sut.confirmPairing(awaitCode(), isAuthenticated = true)
        runCurrent()

        sut.cancelPairing()

        assertIs<LinkError.PeerAborted>(watch.await().exceptionOrNull())
        runCurrent()
        assertIs<LinkError.Cancelled>(failure(sut.pairing.value))
        assertTrue(storedSeeds.isEmpty())
    }

    @Test
    fun `a cancel with no pairing running forgets the last one's end`() = test {
        setUp()
        network.isWatchNearby = false
        sut.startPairing()
        runCurrent()
        assertIs<WatchPairingStatus.Failed>(sut.pairing.value)

        sut.cancelPairing()

        assertEquals(WatchPairingStatus.Idle, sut.pairing.value)
    }

    @Test
    fun `a watch pairs after an earlier pairing was cancelled`() = test {
        setUp()
        nodesGate = CompletableDeferred()
        sut.startPairing()
        runCurrent()
        sut.cancelPairing()
        nodesGate?.complete(Unit)
        runCurrent()
        nodesGate = null

        assertEquals(WatchPairingStatus.Paired, pair())
        assertNotNull(store.load())
    }

    @Test
    fun `a pairing started while the cancelled one is still ending runs, and the old end never shows`() = test {
        setUp()
        val first = watchSession()
        val firstWatch = async { runCatching { first.run() } }
        sut.startPairing()
        awaitCode()
        val shown = mutableListOf<WatchPairingStatus>()
        val collecting = async { sut.pairing.collect { shown += it } }

        // The sheet's Pair tap: it cancels what runs, then starts.
        sut.cancelPairing()
        sut.startPairing()
        assertEquals(WatchPairingStatus.Running(PairingState.Connecting), sut.pairing.value)
        assertIs<LinkError.PeerAborted>(firstWatch.await().exceptionOrNull())
        val second = watchSession()
        val secondWatch = async { runCatching { second.run() } }
        second.confirmShown()
        sut.confirmPairing(awaitCode(), isAuthenticated = false)
        secondWatch.await().onSuccess { watchLink.onPaired(it) }
        runCurrent()
        collecting.cancel()

        assertEquals(WatchPairingStatus.Paired, sut.pairing.value)
        assertTrue(shown.none { it is WatchPairingStatus.Failed })
    }

    @Test
    fun `a pairing queued while the cancelled one is still ending keeps the watch it was started for`() = test {
        setUp()
        val first = watchSession()
        val firstWatch = async { runCatching { first.run() } }
        sut.startPairing()
        awaitCode()

        sut.cancelPairing()
        sut.startPairing("another-watch")
        assertIs<LinkError.PeerAborted>(firstWatch.await().exceptionOrNull())
        runCurrent()

        assertIs<WatchLinkError.NoWatch>(failure(sut.pairing.value))
    }

    // endregion

    @Test
    fun `unpair waits for the watch and then forgets it`() = test {
        setUp()
        pair()
        network.isConnected = false

        sut.remove(isErase = false).getOrThrow()
        assertEquals(Removal.Unpair, assertNotNull(store.load()).removal)

        network.reconnect()
        runCurrent()

        assertNull(store.load())
        assertNull(watchStore.load())
        assertEquals(0, erases)
        assertTrue(phoneKeys.keys.isEmpty())
    }

    @Test
    fun `erase deletes the wallet on the watch and forgets it once acknowledged`() = test {
        setUp()
        pair()

        sut.remove(isErase = true).getOrThrow()
        runCurrent()

        assertEquals(1, erases)
        assertNull(store.load())
    }

    @Test
    fun `forgetting the watch, as when the phone's wallet is wiped, unpairs and never erases`() = test {
        setUp()
        pair()

        sut.forget().getOrThrow()
        runCurrent()

        assertNull(store.load())
        assertNull(watchStore.load())
        assertEquals(0, erases)
        verify(keychain, never()).wipe()
    }

    // region shared guards

    @Test
    fun `pairing publishes the phone's own invoices, quickpay count and open sends to the watch`() = test {
        setUp()
        val nowSecs = NOW / 1_000
        cacheStore.addSparkOwnInvoice(HASH, nowSecs + 3_600, nowSecs)
        cacheStore.update { it.copy(quickPayLedger = QuickPayLedger(1, "2026-11-28", 250)) }
        cacheStore.addSparkUncertainSend(HASH, nowSecs - 10, "attempt-0")

        pair()

        assertEquals(listOf(PeerInvoice(HASH, nowSecs + 3_600)), watchGot.invoices)
        assertEquals(QuickPayDoc("2026-11-28", 250), watchGot.quickPay)
        assertEquals(listOf(OpenSend("attempt-0", HASH, startedAtSecs = nowSecs - 10)), watchGot.sends)
    }

    @Test
    fun `a send the phone settles is withdrawn from the watch's list`() = test {
        setUp()
        cacheStore.addSparkUncertainSend(HASH, 1, "attempt-0")
        pair()

        cacheStore.removeSparkUncertainSend(HASH)
        runCurrent()

        assertEquals(emptyList(), watchGot.sends)
    }

    @Test
    fun `the phone publishes its guard documents again once the watch's first status shows it noted the pairing`() =
        test {
            setUp()
            cacheStore.update { it.copy(quickPayLedger = QuickPayLedger(1, "2026-11-28", 250)) }

            // The phone notes the pairing first, so the watch drops what the phone publishes at once.
            pair()

            val quickPay = LinkPaths.guard(LinkRole.Phone, LinkGuards.QUICKPAY)
            assertEquals(2, network.sent.count { it.isState && it.path.endsWith(quickPay) })
            assertEquals(QuickPayDoc("2026-11-28", 250), watchGot.quickPay)
            assertEquals(emptyList(), watchGot.invoices)
            assertEquals(emptyList(), watchGot.sends)
        }

    @Test
    fun `the watch's invoices, count and open sends are kept for the guards, apart from the phone's own`() = test {
        setUp()
        pair()
        val nowSecs = NOW / 1_000
        val send = OpenSend("key-0", paymentHash = HASH, expiresAtSecs = nowSecs + 60, startedAtSecs = nowSecs)

        watchLink.publishInvoices(listOf(PeerInvoice(HASH.uppercase(), nowSecs + 3_600)))
        watchLink.publishQuickPay(QuickPayDoc("2026-11-28", 400))
        watchLink.publishSends(listOf(send))
        runCurrent()

        assertTrue(store.hasWatchInvoice(HASH, nowSecs))
        assertFalse(store.hasWatchInvoice(HASH, nowSecs + 3_600))
        assertTrue(cacheStore.data.first().sparkOwnInvoices.isEmpty())
        assertEquals(QuickPayDoc("2026-11-28", 400), store.watchQuickPay())
        assertEquals(listOf(send), store.watchSends())
    }

    @Test
    fun `a send the watch lists again keeps the start it had when it first arrived`() = test {
        setUp()
        pair()
        val nowSecs = NOW / 1_000
        val send = OpenSend("key-0", paymentHash = HASH, startedAtSecs = nowSecs + 9_000)
        watchLink.publishSends(listOf(send))
        runCurrent()

        nowMs += 60_000
        watchLink.publishSends(listOf(send, OpenSend("key-1", paymentHash = OWN_HASH, startedAtSecs = nowSecs)))
        runCurrent()

        assertEquals(listOf(nowSecs, nowSecs), store.watchSends().map { it.startedAtSecs })
    }

    @Test
    fun `the phone publishes a count of no day before it spent anything under quickpay`() = test {
        setUp()

        pair()

        assertEquals(QuickPayDoc(LinkGuards.NO_DAY, 0), watchGot.quickPay)
    }

    @Test
    fun `a full watch document with endless expiries leaves the phone's own invoices, and the next replaces it`() =
        test {
            setUp()
            val nowSecs = NOW / 1_000
            cacheStore.addSparkOwnInvoice(OWN_HASH, nowSecs + 3_600, nowSecs)
            pair()
            val forged = List(2 * InvoicesDoc.MAX_INVOICES) { PeerInvoice("%064x".format(it), Long.MAX_VALUE) }

            forged.chunked(InvoicesDoc.MAX_INVOICES).forEach { watchLink.publishInvoices(it) }
            runCurrent()

            val kept = linkData.data.first().watchInvoices
            assertEquals(InvoicesDoc.MAX_INVOICES, kept.size)
            assertTrue(kept.values.all { it == nowSecs + LinkGuards.MAX_EXPIRY_AHEAD_SECS })
            assertEquals(mapOf(OWN_HASH to nowSecs + 3_600), cacheStore.data.first().sparkOwnInvoices)
            assertTrue(cacheStore.hasSparkOwnInvoice(OWN_HASH, nowSecs))

            watchLink.publishInvoices(listOf(PeerInvoice(HASH, nowSecs + 60)))
            runCurrent()

            assertEquals(mapOf(HASH to nowSecs + 60), linkData.data.first().watchInvoices)
            // The watch's hashes are never sent back to it as the phone's.
            assertEquals(listOf(PeerInvoice(OWN_HASH, nowSecs + 3_600)), watchGot.invoices)
        }

    @Test
    fun `unpairing drops the watch's invoices, count and open sends`() = test {
        setUp()
        pair()
        val nowSecs = NOW / 1_000
        watchLink.publishInvoices(listOf(PeerInvoice(HASH, nowSecs + 3_600)))
        watchLink.publishQuickPay(QuickPayDoc("2026-11-28", 400))
        watchLink.publishSends(listOf(OpenSend("key-0", paymentHash = HASH)))
        runCurrent()

        sut.remove(isErase = false).getOrThrow()
        runCurrent()

        assertNull(store.load())
        assertNull(store.watchQuickPay())
        assertTrue(store.watchSends().isEmpty())
        assertFalse(store.hasWatchInvoice(HASH, nowSecs))
        // Only the install id and the note that the watch was paired, which keeps the pair prompt away, are left.
        val expected = WatchLinkData(
            installId = linkData.data.first().installId,
            pairPromptNodeIds = listOf(network.watch.nodeId),
        )
        assertEquals(expected, linkData.data.first())
    }

    @Test
    fun `what a watch said holds nothing without a pairing, as when its state could not be cleared`() = test {
        val left = WatchLinkData(
            watchInvoices = mapOf(HASH to Long.MAX_VALUE),
            watchQuickPay = QuickPayDoc("2026-11-28", 400),
            watchSends = listOf(OpenSend("key-0", paymentHash = HASH)),
        )

        val unpaired = WatchLinkStore(InMemoryDataStore(left))

        assertFalse(unpaired.hasWatchInvoice(HASH, 0))
        assertNull(unpaired.watchQuickPay())
        assertTrue(unpaired.watchSends().isEmpty())
    }

    // endregion

    @Test
    fun `the install id is made once and kept`() = test {
        setUp()

        val first = store.installId()

        assertEquals(Handshake.ID_BYTES, first.size)
        assertTrue(first.contentEquals(store.installId()))
    }

    // region payment handoff

    private fun TestScope.handOff(): MutableList<PayOnWatchResult> {
        val results = mutableListOf<PayOnWatchResult>()
        backgroundScope.launch { sut.payOnWatch(INVOICE).collect { results += it } }
        runCurrent()
        return results
    }

    @Test
    fun `watch changes that cannot be followed end quietly`() = test {
        nodeChangesFailure = IllegalStateException("listener not registered")
        setUp()

        assertEquals(emptyList(), sut.watchChanges.toList())
    }

    @Test
    fun `the paired watch is reachable only while it is paired and connected`() = test {
        setUp()
        assertFalse(sut.isWatchReachable())

        pair()
        assertTrue(sut.isWatchReachable())

        network.isConnected = false
        assertFalse(sut.isWatchReachable())
    }

    @Test
    fun `a handed-off request reaches the watch and its link opens there`() = test {
        setUp()
        pair()

        val results = handOff()

        assertEquals(listOf(PayOnWatchResult.Sent), results)
        val request = payRequests.single()
        assertEquals(INVOICE, request.input)
        assertEquals(LinkPaths.payUri(request.id), network.opened.last())
    }

    @Test
    fun `a busy watch is said to be busy, and nothing opens on it`() = test {
        setUp()
        pair()
        payAnswer = PayResult.Busy
        val opened = network.opened.size

        assertEquals(listOf(PayOnWatchResult.Busy), handOff())
        assertEquals(opened, network.opened.size)
    }

    @Test
    fun `a watch that refuses is said to have refused, and one that is away is not reachable`() = test {
        setUp()
        pair()
        payAnswer = PayResult.Refused
        val opened = network.opened.size
        assertEquals(listOf(PayOnWatchResult.Refused), handOff())
        assertEquals(opened, network.opened.size)

        network.isConnected = false
        assertEquals(listOf(PayOnWatchResult.Unreachable), handOff())
    }

    @Test
    fun `a watch that never answers is not reachable once the wait ends`() = test {
        setUp()
        pair()
        network.intercept = { if (it.path.endsWith(LinkPaths.PAY_RESULT)) null else it.payload }

        val results = handOff()
        assertTrue(results.isEmpty())
        testScheduler.advanceTimeBy(11_000)
        runCurrent()

        assertEquals(listOf(PayOnWatchResult.Unreachable), results)
    }

    @Test
    fun `a request the watch dropped later for a send under way turns the line to busy`() = test {
        setUp()
        pair()
        val results = handOff()

        watchLink.answerPay(payRequests.single().id, PayResult.Busy)
        runCurrent()

        assertEquals(listOf(PayOnWatchResult.Sent, PayOnWatchResult.Busy), results)
    }

    @Test
    fun `a request the watch dropped later where it cannot show it turns the line to refused`() = test {
        setUp()
        pair()
        val results = handOff()

        watchLink.answerPay(payRequests.single().id, PayResult.Refused)
        runCurrent()

        assertEquals(listOf(PayOnWatchResult.Sent, PayOnWatchResult.Refused), results)
    }

    @Test
    fun `the answer to another request never turns the line`() = test {
        setUp()
        pair()
        val results = handOff()

        watchLink.answerPay("ef".repeat(16), PayResult.Refused)
        runCurrent()

        assertEquals(listOf(PayOnWatchResult.Sent), results)
    }

    @Test
    fun `no request is handed over without a pairing`() = test {
        setUp()

        assertEquals(listOf(PayOnWatchResult.Unreachable), handOff())
        assertTrue(payRequests.isEmpty())
    }

    // endregion

    // region install prompt

    @Test
    fun `a connected watch without bitkit is found, and the play listing opens on it`() = test {
        setUp()
        network.hasWatchApp = false

        val watch = assertNotNull(sut.watchWithoutApp())
        sut.installOnWatch(watch.id).getOrThrow()

        assertEquals("market://details?id=$APP_ID", network.opened.last())
    }

    @Test
    fun `a watch with bitkit, or none, is no watch to install on`() = test {
        setUp()
        assertNull(sut.watchWithoutApp())

        network.isConnected = false
        assertNull(sut.watchWithoutApp())
        assertTrue(sut.installOnWatch("watch-node").isFailure)
    }

    // endregion

    // region pair prompt

    @Test
    fun `a connected watch with bitkit nearby is offered to pair until it was offered once`() = test {
        setUp()

        val watch = assertNotNull(sut.watchToOfferPairing())
        assertEquals(network.watch.nodeId, watch.id)

        sut.notePairPrompt(watch.id)
        assertNull(sut.watchToOfferPairing())
    }

    @Test
    fun `a watch without bitkit, one reached through the cloud, or none is not offered to pair`() = test {
        setUp()

        network.hasWatchApp = false
        assertNull(sut.watchToOfferPairing())

        network.hasWatchApp = true
        network.isWatchNearby = false
        assertNull(sut.watchToOfferPairing())

        network.isConnected = false
        assertNull(sut.watchToOfferPairing())
    }

    @Test
    fun `no watch is offered to pair while one is paired, nor once it was unpaired`() = test {
        setUp()
        pair()

        assertNull(sut.watchToOfferPairing())

        sut.forget().getOrThrow()
        runCurrent()
        assertNull(store.load())
        assertEquals(listOf(network.watch.nodeId), store.pairPromptNodeIds())
        assertNull(sut.watchToOfferPairing())
    }

    @Test
    fun `a pairing for the watch the prompt offered pairs that watch, and no other`() = test {
        setUp()

        sut.startPairing("another-watch")
        runCurrent()
        assertIs<WatchLinkError.NoWatch>(failure(sut.pairing.value))
        sut.cancelPairing()

        assertEquals(WatchPairingStatus.Paired, pair(nodeId = network.watch.nodeId))
    }

    @Test
    fun `a pairing that fails leaves the watch to be offered again`() = test {
        hasWatchWallet = false
        setUp()
        settings.update { it.copy(isPinEnabled = false) }

        assertIs<LinkError.PinRequired>(failure(pair(nodeId = network.watch.nodeId)))

        assertEquals(network.watch.nodeId, sut.watchToOfferPairing()?.id)
    }

    @Test
    fun `a wiped phone offers the watches again`() = test {
        setUp()
        sut.notePairPrompt(network.watch.nodeId)

        sut.clearPairPrompts().getOrThrow()

        assertEquals(network.watch.nodeId, sut.watchToOfferPairing()?.id)
    }

    @Test
    fun `only the latest watches offered are remembered`() = test {
        setUp()

        repeat(WatchLinkStore.PAIR_PROMPTS_KEPT) { sut.notePairPrompt("other-$it") }
        sut.notePairPrompt("other-0")
        sut.notePairPrompt(network.watch.nodeId)

        val kept = store.pairPromptNodeIds()
        assertEquals(WatchLinkStore.PAIR_PROMPTS_KEPT, kept.size)
        assertEquals(network.watch.nodeId, kept.last())
        assertTrue("other-0" in kept)
        assertFalse("other-1" in kept)
    }

    // endregion
}
