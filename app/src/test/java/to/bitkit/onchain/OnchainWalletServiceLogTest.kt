package to.bitkit.onchain

import com.synonym.bitkitcore.OnchainAddressType
import com.synonym.bitkitcore.OnchainWalletException
import com.synonym.bitkitcore.OnchainWalletInterface
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.WatchOnlyAccountStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.models.WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE
import to.bitkit.models.WatchOnlyAccountRecord
import to.bitkit.models.WatchOnlyAccountSetupState
import to.bitkit.test.InMemoryDataStore
import to.bitkit.utils.Logger
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What the service writes to the log on its failure paths, read back from the log itself. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OnchainWalletServiceLogTest {
    private companion object {
        const val MNEMONIC = "legal winner thank year wave sausage worth useful legal winner thank yellow"
        const val PASSPHRASE = "correct horse battery staple"
        const val XPUB = "tpubFAKE0000000000000000000000000000000000000000000000000000"
        const val SEED_XPUB = "tpubSEED0000000000000000000000000000000000000000000000000000"
        const val STORE_PATH = "/no_backup/onchain/regtest/wallet0"
    }

    private val keychain = mock<Keychain>()
    private val settingsStore = mock<SettingsStore>()
    private val watchOnlyAccountStore = mock<WatchOnlyAccountStore>()
    private val core = mock<OnchainWalletCore>()
    private val dispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Logger.reset()
        ShadowLog.clear()
    }

    @Test
    fun `the failure paths of open, stop and wipe log no mnemonic, passphrase or xpub`() = runTest(dispatcher) {
        val account = WatchOnlyAccountRecord(
            id = "record-1",
            walletIndex = 0,
            accountIndex = 1,
            addressType = WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE,
            xpub = XPUB,
            requestFingerprint = "fingerprint",
            createdAt = 0,
            name = "Server",
            isTrackingEnabled = true,
            setupState = WatchOnlyAccountSetupState.Active,
        )
        val wallet = mock<OnchainWalletInterface>()
        val mismatch = OnchainWalletException.AccountXpubMismatch()
        whenever(wallet.listMonitoredAddressTypes()).thenReturn(listOf(OnchainAddressType.NATIVE_SEGWIT))
        whenever(wallet.listOnchainWalletAccounts()).thenReturn(emptyList())
        whenever(wallet.exportOnchainWalletAccountXpub(any(), any())).thenReturn(SEED_XPUB)
        whenever(wallet.addOnchainWalletAccount(any(), any(), any())).thenAnswer { throw mismatch }
        whenever(wallet.stop()).thenAnswer { throw OnchainWalletException.Internal("panic") }
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(MNEMONIC)
        whenever(keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)).thenReturn(PASSPHRASE)
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData()))
        whenever(watchOnlyAccountStore.load()).thenReturn(listOf(account))
        whenever(core.storagePath(any())).thenReturn(STORE_PATH)
        whenever(core.storeExists(any())).thenReturn(true)
        val outcomes = ArrayDeque<Any>(listOf(OnchainWalletException.StoreCorrupt("not a database"), mismatch, wallet))
        whenever(core.open(any(), anyOrNull(), any(), any(), any())).thenAnswer {
            when (val outcome = outcomes.removeFirst()) {
                is Throwable -> throw outcome
                else -> outcome
            }
        }
        val sut = OnchainWalletService(
            ioDispatcher = dispatcher,
            keychain = keychain,
            settingsStore = settingsStore,
            watchOnlyAccountStore = watchOnlyAccountStore,
            floorStore = OnchainRevealFloorStore(InMemoryDataStore(OnchainRevealFloorData())),
            core = core,
        )

        val result = sut.open(0, null)
        runCatching { sut.stop() }
        sut.wipe(0)

        val output = ShadowLog.getLogs().joinToString("\n") { "${it.msg} ${it.throwable}" } + result
        assertTrue("without its floors" in output)
        assertTrue("not a database" in output)
        assertTrue("opening without them" in output)
        assertTrue("record-1" in output)
        assertTrue("Failed to stop" in output)
        listOf(MNEMONIC, PASSPHRASE, XPUB, "legal winner", "tpub").forEach { secret ->
            assertFalse(secret in output, "The log has '$secret'")
        }
    }
}
