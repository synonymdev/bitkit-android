package to.bitkit.wear.link

import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.wear.data.FakeOwnInvoiceStore
import to.bitkit.wear.data.FakeQuickPaySpendStore
import to.bitkit.wear.data.FakeUncertainSendStore
import to.bitkit.wear.data.HandoffStore
import to.bitkit.wear.data.PhoneStateSink
import to.bitkit.wear.data.PhoneStateSource
import to.bitkit.wear.data.SendMonitor
import to.bitkit.wear.data.UncertainSend
import to.bitkit.wear.models.BitcoinDisplayUnit
import to.bitkit.wear.models.PhoneSettings
import to.bitkit.wear.models.PrimaryDisplay
import to.bitkit.wear.models.QuickPayLimits
import to.bitkit.wear.models.WatchQuickPayLimits
import to.bitkit.wear.repositories.PhoneLinkRepo
import to.bitkit.wear.repositories.WalletRepo
import to.bitkit.wear.repositories.WatchPairingStatus
import to.bitkit.wear.security.FakeBip39
import to.bitkit.wear.security.FakeDeviceLock
import to.bitkit.wear.security.FakeSeedStore
import to.bitkit.wear.security.KeyBacking
import to.bitkit.wear.security.SeedStoreError
import to.bitkit.wear.security.WalletSeed
import to.bitkit.wear.test.BaseUnitTest
import to.bitkit.wear.test.InMemoryDataStore
import to.bitkit.wearlink.AttestationPolicy
import to.bitkit.wearlink.AttestationVerifier
import to.bitkit.wearlink.Handshake
import to.bitkit.wearlink.LinkError
import to.bitkit.wearlink.LinkGuards
import to.bitkit.wearlink.LinkPaths
import to.bitkit.wearlink.LinkRole
import to.bitkit.wearlink.OpenSend
import to.bitkit.wearlink.PairedLink
import to.bitkit.wearlink.PairingState
import to.bitkit.wearlink.PairingThrottle
import to.bitkit.wearlink.PayResult
import to.bitkit.wearlink.PayResultDoc
import to.bitkit.wearlink.PeerInvoice
import to.bitkit.wearlink.PeerStateListener
import to.bitkit.wearlink.PhoneLink
import to.bitkit.wearlink.PhonePairing
import to.bitkit.wearlink.PhonePairingEnv
import to.bitkit.wearlink.QuickPayDoc
import to.bitkit.wearlink.Removal
import to.bitkit.wearlink.SeedPayload
import to.bitkit.wearlink.SettingsDoc
import to.bitkit.wearlink.StoreFailure
import to.bitkit.wearlink.WalletLink
import to.bitkit.wearlink.testing.FakeLinkNetwork
import to.bitkit.wearlink.testing.InMemoryLinkKeyStore
import to.bitkit.wearlink.testing.InMemoryRecordStore
import to.bitkit.wearlink.testing.InMemoryThrottleStore
import to.bitkit.wearlink.testing.SoftwareAgreementKey
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The watch's link repository against the real protocol, with the phone's side played by `:wearlink`'s own phone
 * classes over the in-process carrier.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PhoneLinkRepoTest : BaseUnitTest(StandardTestDispatcher()) {
    private companion object {
        const val APP_ID = "to.bitkit.dev"
        const val NOW = 1_800_000_000_000L
        const val MNEMONIC = "abandon ability able about"
        val HASH = "ab".repeat(32)
        val REQUEST_ID = "cd".repeat(16)
        const val INVOICE = "lnbcrt10u1pinvoice"
        const val PASSPHRASE = "pass"
        val bip39 = FakeBip39()

        /** The network name of this build, as `Env.network` gives it. */
        const val NETWORK = "REGTEST"

        fun secret(mnemonic: String, passphrase: String?) =
            WalletLink.secret(bip39.toSeed(mnemonic, passphrase), NETWORK)
    }

    private val watchKeys = InMemoryLinkKeyStore()
    private val phoneKeys = InMemoryLinkKeyStore()
    private val phoneStore = InMemoryRecordStore()
    private val seedStore = FakeSeedStore()
    private val walletRepo = mock<WalletRepo>()
    private val sink = mock<PhoneStateSink>()
    private val agreementKey = SoftwareAgreementKey()
    private val ownInvoices = FakeOwnInvoiceStore()
    private val spend = FakeQuickPaySpendStore()
    private val uncertainSends = FakeUncertainSendStore()
    private val handoffs = HandoffStore { NOW }
    private val sendMonitor = SendMonitor()

    /** What the phone's side holds of the watch's guard documents. */
    private val phonePeer = object : PeerStateListener {
        var invoices: List<PeerInvoice>? = null
        var quickPay: QuickPayDoc? = null
        var sends: List<OpenSend>? = null

        override suspend fun applyInvoices(invoices: List<PeerInvoice>) = run { this.invoices = invoices }

        override suspend fun applyQuickPay(quickPay: QuickPayDoc) = run { this.quickPay = quickPay }

        override suspend fun applySends(sends: List<OpenSend>) = run { this.sends = sends }

        override suspend fun clearPeerState() {
            invoices = null
            quickPay = null
            sends = null
        }
    }

    private lateinit var network: FakeLinkNetwork
    private lateinit var store: WatchLinkStore
    private lateinit var phoneLink: PhoneLink
    private lateinit var sut: PhoneLinkRepo
    private var phoneSeed = SeedPayload(NETWORK, MNEMONIC, PASSPHRASE)
    private var isWipePending = false

    private fun TestScope.setUp() {
        network = FakeLinkNetwork(backgroundScope)
        store = WatchLinkStore(InMemoryDataStore(emptyPreferences()))
        phoneLink = PhoneLink(network.phone, phoneKeys, phoneStore, phonePeer, nowMs = { NOW })
        network.phone.attach { packet -> runCatching { phoneLink.onPacket(packet) } }
        whenever { walletRepo.restore(any()) }.doAnswer {
            seedStore.seed = it.getArgument<WalletSeed>(0)
            Result.success(Unit)
        }
        whenever { walletRepo.eraseByPhone() }.thenReturn(Result.success(Unit))
        whenever { walletRepo.noteEraseByPhone() }.thenReturn(Result.success(Unit))
        whenever { walletRepo.isWipePending() }.thenReturn(isWipePending)
        whenever { walletRepo.recover() }.thenReturn(Result.success(Unit))
        sut = PhoneLinkRepo(
            ioDispatcher = testDispatcher,
            transport = network.watch,
            keys = watchKeys,
            agreementKey = agreementKey,
            store = store,
            walletRepo = walletRepo,
            seedStore = seedStore,
            bip39 = bip39,
            sink = sink,
            deviceLock = FakeDeviceLock(),
            ownInvoiceStore = ownInvoices,
            spendStore = spend,
            uncertainSendStore = uncertainSends,
            appId = APP_ID,
            nowMs = { NOW },
            handoffs = handoffs,
            sendMonitor = sendMonitor,
        )
    }

    private val phoneEnv = object : PhonePairingEnv {
        override val appId = APP_ID
        override val name = "Pixel 9"
        override val verifier = AttestationVerifier(AttestationPolicy(APP_ID, emptySet(), nowMs = { NOW }))
        override val isUnverifiedTransferAllowed = true
        override val throttle = PairingThrottle(InMemoryThrottleStore()) { NOW }
        override val keys = phoneKeys

        override suspend fun phoneId() = ByteArray(Handshake.ID_BYTES) { 1 }

        override suspend fun isPinSet() = true

        override suspend fun attestationStatus() = null

        override suspend fun walletSecret() = secret(MNEMONIC, PASSPHRASE)

        override suspend fun seed() = phoneSeed
    }

    /** Runs a pairing from the phone against the repository, confirming on both sides. */
    private suspend fun TestScope.pair(): Result<PairedLink> {
        sut.startPairing()
        val session = PhonePairing(network.phone, phoneLink.pairingPackets, network.phone.nodes().single(), phoneEnv)
        val phone = async { runCatching { session.run() } }
        val confirming = async {
            val code = (session.state.first { it is PairingState.Code } as PairingState.Code).code
            sut.pairing.first { (it as? WatchPairingStatus.Running)?.state is PairingState.Code }
            sut.confirmPairing(code)
            session.confirm(code, isAuthenticated = true)
        }
        val result = phone.await()
        confirming.cancel()
        runCurrent()
        result.onSuccess { phoneLink.onPaired(it) }
        runCurrent()
        return result
    }

    @Test
    fun `a watch without a wallet stores the wallet the phone sends, through the wallet's own restore`() = test {
        setUp()

        val link = pair().getOrThrow()

        verify(walletRepo).restore(WalletSeed(MNEMONIC, PASSPHRASE))
        assertEquals(WatchPairingStatus.Paired(isWalletReceived = true), sut.pairing.value)
        assertEquals(link.pairingId, assertNotNull(store.load()).pairingId)
        assertEquals("Pixel 9", assertNotNull(store.load()).peerName)
    }

    @Test
    fun `a watch that holds the phone's wallet pairs without storing anything`() = test {
        setUp()
        seedStore.seed = WalletSeed(MNEMONIC, PASSPHRASE)

        pair().getOrThrow()

        verify(walletRepo, never()).restore(any())
        assertEquals(WatchPairingStatus.Paired(isWalletReceived = false), sut.pairing.value)
    }

    @Test
    fun `a watch with another wallet does not pair`() = test {
        setUp()
        seedStore.seed = WalletSeed(MNEMONIC, "another passphrase")

        val result = pair()

        assertIs<LinkError.PeerAborted>(result.exceptionOrNull())
        assertIs<LinkError.DifferentWallet>((sut.pairing.value as WatchPairingStatus.Failed).error)
        assertNull(store.load())
    }

    @Test
    fun `a phrase that fails the checksum is not stored`() = test {
        setUp()
        phoneSeed = SeedPayload(NETWORK, "abandon ability able above", null)

        val error = assertIs<LinkError.TransferFailed>(pair().exceptionOrNull())

        assertEquals(StoreFailure.InvalidPhrase, error.reason)
        verify(walletRepo, never()).restore(any())
        assertNull(store.load())
    }

    @Test
    fun `a wallet of another network is not stored`() = test {
        setUp()
        phoneSeed = SeedPayload("bitcoin", MNEMONIC, null)

        val error = assertIs<LinkError.TransferFailed>(pair().exceptionOrNull())

        assertEquals(StoreFailure.WrongNetwork, error.reason)
        verify(walletRepo, never()).restore(any())
    }

    @Test
    fun `a watch without secure hardware refuses the wallet and says why`() = test {
        setUp()
        whenever { walletRepo.restore(any()) }
            .thenReturn(Result.failure(SeedStoreError.InsecureKey(KeyBacking.Software)))

        val error = assertIs<LinkError.TransferFailed>(pair().exceptionOrNull())

        assertEquals(StoreFailure.InsecureKey, error.reason)
        assertNull(store.load())
        assertTrue(watchKeys.keys.isEmpty())
    }

    @Test
    fun `the phone's pushed settings go to the sink as a push, held to the backup's rules`() = test {
        setUp()
        seedStore.seed = WalletSeed(MNEMONIC, PASSPHRASE)
        pair().getOrThrow()

        phoneLink.publishSettings(SettingsDoc("fiat", "CLASSIC", "EUR", true, 10, 3, changedAtMs = 500))
        runCurrent()

        val expected = PhoneSettings(
            primaryDisplay = PrimaryDisplay.FIAT,
            displayUnit = BitcoinDisplayUnit.CLASSIC,
            selectedCurrency = "EUR",
            quickPay = QuickPayLimits(isEnabled = true, amountUsd = 10, dailyMultiplier = 3),
        )
        verify(sink).applySettings(expected, PhoneStateSource.Push(500), NOW)
        assertTrue(assertNotNull(phoneStore.load()).isSettingsUpToDate)
    }

    @Test
    fun `pushed QuickPay values outside the phone's sliders turn QuickPay off`() = test {
        setUp()
        seedStore.seed = WalletSeed(MNEMONIC, PASSPHRASE)
        pair().getOrThrow()

        phoneLink.publishSettings(SettingsDoc("BITCOIN", "MODERN", "usd", true, 5_000, 3, changedAtMs = 500))
        runCurrent()

        val expected = PhoneSettings(
            primaryDisplay = PrimaryDisplay.BITCOIN,
            displayUnit = BitcoinDisplayUnit.MODERN,
            selectedCurrency = null,
            quickPay = null,
        )
        verify(sink).applySettings(expected, PhoneStateSource.Push(500), NOW)
    }

    @Test
    fun `the phone's erase runs the wallet's own wipe and ends the pairing`() = test {
        setUp()
        seedStore.seed = WalletSeed(MNEMONIC, PASSPHRASE)
        pair().getOrThrow()

        phoneLink.remove(isErase = true)
        runCurrent()

        inOrder(walletRepo) {
            verify(walletRepo).noteEraseByPhone()
            verify(walletRepo).eraseByPhone()
        }
        assertNull(store.load())
        assertTrue(watchKeys.keys.isEmpty())
        assertNull(phoneStore.load())
    }

    @Test
    fun `an erase that cannot be noted is not run and not acknowledged, and runs when it is delivered again`() = test {
        setUp()
        seedStore.seed = WalletSeed(MNEMONIC, PASSPHRASE)
        pair().getOrThrow()
        whenever { walletRepo.noteEraseByPhone() }.thenReturn(Result.failure(SeedStoreError.Failed()))

        phoneLink.remove(isErase = true)
        runCurrent()

        verify(walletRepo, never()).eraseByPhone()
        assertNotNull(store.load())
        assertEquals(Removal.Erase, assertNotNull(phoneStore.load()).removal)

        whenever { walletRepo.noteEraseByPhone() }.thenReturn(Result.success(Unit))
        network.reconnect()
        runCurrent()

        verify(walletRepo).eraseByPhone()
        assertNull(store.load())
        assertNull(phoneStore.load())
    }

    @Test
    fun `the phone's unpair keeps the wallet and lets the backup import hold again`() = test {
        setUp()
        seedStore.seed = WalletSeed(MNEMONIC, PASSPHRASE)
        pair().getOrThrow()

        phoneLink.remove(isErase = false)
        runCurrent()

        verify(walletRepo, never()).eraseByPhone()
        verify(sink).onPushSourceGone()
        assertNull(store.load())
    }

    @Test
    fun `the phone's invoices, count and open sends go to the sink`() = test {
        setUp()
        seedStore.seed = WalletSeed(MNEMONIC, PASSPHRASE)
        pair().getOrThrow()
        val send = OpenSend("key-0", paymentHash = HASH, expiresAtSecs = 2_000)

        phoneLink.publishInvoices(listOf(PeerInvoice(HASH, 2_000)))
        phoneLink.publishQuickPay(QuickPayDoc("2026-11-28", 300))
        phoneLink.publishSends(listOf(send))
        runCurrent()

        verify(sink).applyPeerInvoices(listOf(PeerInvoice(HASH, 2_000)))
        verify(sink).applyPeerQuickPay(QuickPayDoc("2026-11-28", 300))
        verify(sink).applyPeerSends(listOf(send))
    }

    @Test
    fun `the watch publishes its invoices, count and open sends once paired, and again when they change`() = test {
        setUp()
        seedStore.seed = WalletSeed(MNEMONIC, PASSPHRASE)
        ownInvoices.remembered.value = listOf(PeerInvoice(HASH, 2_000))
        spend.reserve("2026-11-28", cents = 120, capCents = 1_000)
        pair().getOrThrow()
        runCurrent()

        assertEquals(listOf(PeerInvoice(HASH, 2_000)), phonePeer.invoices)
        assertEquals(QuickPayDoc("2026-11-28", 120), phonePeer.quickPay)
        assertEquals(emptyList(), phonePeer.sends)

        uncertainSends.begin(UncertainSend("key-0", expiresAtSecs = 2_000uL, paymentHash = HASH))
        spend.release("2026-11-28", cents = 20)
        runCurrent()

        assertEquals(listOf(OpenSend("key-0", HASH, expiresAtSecs = 2_000)), phonePeer.sends)
        assertEquals(QuickPayDoc("2026-11-28", 100), phonePeer.quickPay)
    }

    @Test
    fun `the watch publishes its guard documents again once the phone says it noted the pairing`() = test {
        setUp()
        seedStore.seed = WalletSeed(MNEMONIC, PASSPHRASE)
        ownInvoices.remembered.value = listOf(PeerInvoice(HASH, NOW / 1_000 + 60))
        spend.reserve("2026-11-28", cents = 120, capCents = 1_000)
        uncertainSends.begin(UncertainSend("key-0", paymentHash = HASH))

        // The watch notes the pairing first, so the phone drops what the watch publishes at once.
        pair().getOrThrow()
        runCurrent()

        LinkGuards.KINDS.forEach { kind ->
            val path = LinkPaths.guard(LinkRole.Watch, kind)
            assertEquals(2, network.sent.count { it.isState && it.path.endsWith(path) }, kind)
        }
        assertEquals(listOf(PeerInvoice(HASH, NOW / 1_000 + 60)), phonePeer.invoices)
        assertEquals(QuickPayDoc("2026-11-28", 120), phonePeer.quickPay)
        assertEquals(listOf("key-0"), phonePeer.sends?.map { it.key })
    }

    @Test
    fun `a new pairing and an unpair each clear what a phone said for the guards`() = test {
        setUp()
        seedStore.seed = WalletSeed(MNEMONIC, PASSPHRASE)
        pair().getOrThrow()
        verify(sink).clearPeerState()

        phoneLink.remove(isErase = false)
        runCurrent()

        verify(sink, times(2)).clearPeerState()
    }

    @Test
    fun `a clear of what a phone said that fails does not stop a new pairing or an unpair`() = test {
        setUp()
        seedStore.seed = WalletSeed(MNEMONIC, PASSPHRASE)
        whenever { sink.clearPeerState() }.thenThrow(IllegalStateException("disk"))

        pair().getOrThrow()
        assertNotNull(store.load())

        phoneLink.remove(isErase = false)
        runCurrent()

        assertNull(store.load())
        verify(sink, times(2)).clearPeerState()
    }

    @Test
    fun `the watch publishes a count of no day before it spent anything under quickpay`() = test {
        setUp()
        seedStore.seed = WalletSeed(MNEMONIC, PASSPHRASE)

        pair().getOrThrow()
        runCurrent()

        assertEquals(QuickPayDoc(LinkGuards.NO_DAY, 0), phonePeer.quickPay)
    }

    @Test
    fun `the wearer's unpair tells the phone and forgets it`() = test {
        setUp()
        seedStore.seed = WalletSeed(MNEMONIC, PASSPHRASE)
        pair().getOrThrow()

        sut.unpair().getOrThrow()
        runCurrent()

        assertNull(store.load())
        assertNull(phoneStore.load())
        assertTrue(watchKeys.keys.isEmpty())
    }

    @Test
    fun `an erase that was noted and not finished is finished when the process starts`() = test {
        isWipePending = true

        setUp()
        runCurrent()

        verify(walletRepo).recover()
    }

    @Test
    fun `a start with no erase noted leaves the wallet's storage alone`() = test {
        setUp()
        runCurrent()

        verify(walletRepo, never()).recover()
    }

    @Test
    fun `a pairing asked for after the last one failed waits anew and pairs`() = test {
        setUp()
        seedStore.seed = WalletSeed(MNEMONIC, PASSPHRASE)
        sut.startPairing()
        val first = PhonePairing(network.phone, phoneLink.pairingPackets, network.phone.nodes().single(), phoneEnv)
        val firstPhone = async { runCatching { first.run() } }
        sut.pairing.first { (it as? WatchPairingStatus.Running)?.state is PairingState.Code }
        first.cancel()
        firstPhone.await()
        sut.pairing.first { it is WatchPairingStatus.Failed }

        // The Pair screen still shows that end when the phone asks again.
        assertTrue(pair().isSuccess)
        assertNotNull(store.load())
    }

    @Test
    fun `link keys that no pairing owns are deleted at start`() = test {
        watchKeys.import("wearlink.0102030405060708.phone", ByteArray(32))

        setUp()
        runCurrent()

        assertTrue(watchKeys.keys.isEmpty())
    }

    @Test
    fun `leaving the pair screen ends the pairing and tells the phone`() = test {
        setUp()
        sut.startPairing()
        val session = PhonePairing(network.phone, phoneLink.pairingPackets, network.phone.nodes().single(), phoneEnv)
        val phone = async { runCatching { session.run() } }
        session.state.first { it is PairingState.Code }

        sut.cancelPairing()

        assertIs<LinkError.PeerAborted>(phone.await().exceptionOrNull())
        val failed = sut.pairing.first { it is WatchPairingStatus.Failed } as WatchPairingStatus.Failed
        assertIs<LinkError.Cancelled>(failed.error)
    }

    @Test
    fun `a pair screen opened while the last pairing ends waits anew, without the old code`() = test {
        setUp()
        seedStore.seed = WalletSeed(MNEMONIC, PASSPHRASE)
        sut.startPairing()
        val first = PhonePairing(network.phone, phoneLink.pairingPackets, network.phone.nodes().single(), phoneEnv)
        val firstPhone = async { runCatching { first.run() } }
        val shown = sut.pairing.first { (it as? WatchPairingStatus.Running)?.state is PairingState.Code }
        val code = ((shown as WatchPairingStatus.Running).state as PairingState.Code).code

        // The screen closes and a new one opens before the session has ended.
        sut.cancelPairing()
        sut.startPairing()

        assertEquals(WatchPairingStatus.Running(PairingState.Connecting), sut.pairing.value)
        sut.confirmPairing(code)
        assertIs<LinkError.PeerAborted>(firstPhone.await().exceptionOrNull())
        runCurrent()
        assertEquals(WatchPairingStatus.Running(PairingState.Connecting), sut.pairing.value)

        assertTrue(pair().isSuccess)
        assertNotNull(store.load())
    }

    // region watch limits and the payment handoff

    @Test
    fun `the watch's own quickpay limits the phone pushed go to the sink`() = test {
        setUp()
        seedStore.seed = WalletSeed(MNEMONIC, PASSPHRASE)
        pair().getOrThrow()

        val settings = SettingsDoc(
            primaryDisplay = "fiat",
            isQuickPayEnabled = true,
            quickPayAmount = 10,
            quickPayDailyLimitMultiplier = 3,
            changedAtMs = 500,
            isWatchQuickPayEnabled = true,
            watchQuickPayAmount = 1,
            watchQuickPayDailyLimitMultiplier = 5,
        )
        phoneLink.publishSettings(settings)
        runCurrent()

        val expected = PhoneSettings(
            primaryDisplay = PrimaryDisplay.FIAT,
            displayUnit = null,
            selectedCurrency = null,
            quickPay = QuickPayLimits(true, 10, 3, WatchQuickPayLimits(true, 1, 5)),
        )
        verify(sink).applySettings(expected, PhoneStateSource.Push(500), NOW)
    }

    private fun TestScope.payResults(): MutableList<PayResultDoc> {
        val results = mutableListOf<PayResultDoc>()
        backgroundScope.launch { phoneLink.payResults.collect { results += it } }
        runCurrent()
        return results
    }

    @Test
    fun `a handed-off bolt11 invoice with an amount is kept for its link and answered received`() = test {
        setUp()
        seedStore.seed = WalletSeed(MNEMONIC, PASSPHRASE)
        pair().getOrThrow()
        val results = payResults()

        phoneLink.requestPay(REQUEST_ID, INVOICE)
        runCurrent()

        assertEquals(listOf(PayResultDoc(REQUEST_ID, PayResult.Received)), results)
        assertEquals(INVOICE, handoffs.take(REQUEST_ID))
    }

    @Test
    fun `a handed-off request during a send is answered busy and not kept`() = test {
        setUp()
        seedStore.seed = WalletSeed(MNEMONIC, PASSPHRASE)
        pair().getOrThrow()
        val results = payResults()
        sendMonitor.begin()

        phoneLink.requestPay(REQUEST_ID, INVOICE)
        runCurrent()

        assertEquals(listOf(PayResult.Busy), results.map { it.result })
        assertNull(handoffs.take(REQUEST_ID))
    }

    @Test
    fun `a handed-off request that is no bolt11 invoice with an amount is refused`() = test {
        setUp()
        seedStore.seed = WalletSeed(MNEMONIC, PASSPHRASE)
        pair().getOrThrow()
        val results = payResults()
        val refused = listOf(
            "bitcoin:bcrt1qexample",
            "lnbcrt1pamountless",
            "lightning:lnurl1dp68gurn8ghj7example",
            "user@example.com",
        )

        refused.forEachIndexed { index, input ->
            val id = "e$index".repeat(16)
            phoneLink.requestPay(id, input)
            runCurrent()
            assertNull(handoffs.take(id), input)
        }

        assertEquals(refused.map { PayResult.Refused }, results.map { it.result })
    }

    @Test
    fun `a request the app dropped later is answered then, busy for a send and refused otherwise`() = test {
        setUp()
        seedStore.seed = WalletSeed(MNEMONIC, PASSPHRASE)
        pair().getOrThrow()
        val results = payResults()
        phoneLink.requestPay(REQUEST_ID, INVOICE)
        runCurrent()

        handoffs.onDropped(REQUEST_ID, isBusy = true)
        runCurrent()
        handoffs.onDropped(REQUEST_ID, isBusy = false)
        runCurrent()

        assertEquals(listOf(PayResult.Received, PayResult.Busy, PayResult.Refused), results.map { it.result })
    }

    // endregion
}
