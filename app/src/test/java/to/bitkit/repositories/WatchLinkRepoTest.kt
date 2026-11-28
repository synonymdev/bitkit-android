package to.bitkit.repositories

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.WatchLinkData
import to.bitkit.data.WatchLinkStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.InMemoryDataStore
import to.bitkit.wearlink.AttestationFailure
import to.bitkit.wearlink.Handshake
import to.bitkit.wearlink.LinkError
import to.bitkit.wearlink.PairingState
import to.bitkit.wearlink.PairingThrottle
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

        /** The network name of this build, as `Env.network` gives it. */
        const val NETWORK = "REGTEST"

        fun toSeed(mnemonic: String, passphrase: String?) = "$mnemonic|${passphrase.orEmpty()}".encodeToByteArray()
    }

    private val phoneKeys = InMemoryLinkKeyStore()
    private val watchKeys = InMemoryLinkKeyStore()
    private val watchStore = InMemoryRecordStore()
    private val keychain = mock<Keychain>()
    private val settingsStore = mock<SettingsStore>()
    private val settings = MutableStateFlow(SettingsData(isQuickPayEnabled = true, quickPayAmount = 10))
    private val appliedSettings = mutableListOf<SettingsDoc>()
    private val storedSeeds = mutableListOf<SeedPayload>()
    private var erases = 0
    private var nowMs = NOW
    private val clock = object : Clock {
        override fun now(): Instant = Instant.fromEpochMilliseconds(nowMs)
    }

    /** Whether the watch holds the phone's wallet; without one it is sent the seed. */
    private var hasWatchWallet = true

    private lateinit var network: FakeLinkNetwork
    private lateinit var store: WatchLinkStore
    private lateinit var watchLink: WatchLink
    private lateinit var sut: WatchLinkRepo

    private fun TestScope.setUp(isUnverifiedTransferAllowed: Boolean = true) {
        network = FakeLinkNetwork(backgroundScope)
        store = WatchLinkStore(InMemoryDataStore(WatchLinkData()))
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

                override suspend fun erase() {
                    erases++
                }

                override suspend fun onUnpaired() = Unit
            },
            info = { WatchInfo("1.0", isLockSet = false) },
            nowMs = { nowMs },
        )
        network.watch.attach { packet -> runCatching { watchLink.onPacket(packet) } }
        sut = WatchLinkRepo(
            ioDispatcher = testDispatcher,
            transport = network.phone,
            keys = phoneKeys,
            store = store,
            keychain = keychain,
            settingsStore = settingsStore,
            clock = clock,
            appId = APP_ID,
            signingDigests = { setOf("00") },
            isUnverifiedTransferAllowed = isUnverifiedTransferAllowed,
            toSeed = ::toSeed,
        )
    }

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
    private suspend fun TestScope.pair(isAuthenticated: Boolean = true): WatchPairingStatus {
        val session = WatchPairing(network.watch, watchLink.pairingPackets, watchEnv)
        val watch = async { runCatching { session.run() } }
        sut.startPairing()
        val confirming = async {
            session.state.first { it is PairingState.Code }
            sut.pairing.first { (it as? WatchPairingStatus.Running)?.state is PairingState.Code }
            session.confirm()
            sut.confirmPairing(isAuthenticated)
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

    @Test
    fun `the install id is made once and kept`() = test {
        setUp()

        val first = store.installId()

        assertEquals(Handshake.ID_BYTES, first.size)
        assertTrue(first.contentEquals(store.installId()))
    }
}
