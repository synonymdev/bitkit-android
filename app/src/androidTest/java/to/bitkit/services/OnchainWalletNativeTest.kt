package to.bitkit.services

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.synonym.bitkitcore.Network
import com.synonym.bitkitcore.OnchainAddressType
import com.synonym.bitkitcore.OnchainKeychainKind
import com.synonym.bitkitcore.OnchainWallet
import com.synonym.bitkitcore.OnchainWalletConfig
import com.synonym.bitkitcore.OnchainWalletException
import com.synonym.bitkitcore.OnchainWalletInterface
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import to.bitkit.onchain.OnchainWalletCore
import to.bitkit.test.annotations.CoreServiceIntegration
import to.bitkit.test.annotations.DeviceIntegration
import java.io.File
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Loads the bitkit-core library on the device and opens its on-chain wallet. It needs no server and no funds: opening
 * a wallet and taking an address make no network call. The seed is the public test seed of BIP 84 and each test has a
 * store of its own under the cache directory, so no wallet of the app is read or changed.
 */
@RunWith(AndroidJUnit4::class)
@DeviceIntegration
@CoreServiceIntegration
class OnchainWalletNativeTest {
    private companion object {
        const val MNEMONIC =
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"

        // The test vectors of BIP 84 for this mnemonic: m/84'/0'/0'/0/0, m/84'/0'/0'/0/1 and m/84'/0'/0'/1/0
        const val FIRST_RECEIVE_ADDRESS = "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu"
        const val SECOND_RECEIVE_ADDRESS = "bc1qnjg0jd8228aq7egyzacy8cys3knf9xvrerkf9g"
        const val FIRST_CHANGE_ADDRESS = "bc1q8c6fshw2dlwun7ekn9qwf37cu2rn755upcp6el"

        /**
         * The receive address at index 19 of this mnemonic on mainnet. ldk-node's own test data stores the index 19
         * for a wallet whose last revealed address is this one (vss-rust-client-ffi `src/ldk_onchain/vectors.json`).
         */
        const val LDK_INDEX = 19u
        const val LDK_LAST_REVEALED_ADDRESS = "bc1q27yd7vz8m5kz230wuyncfe3pyazez6ah58yzy0"

        /** Nothing listens here. Opening must not connect, and no test syncs. */
        const val UNREACHABLE_ELECTRUM_URL = "tcp://127.0.0.1:9"

        val TIMEOUT = 60.seconds

        val CONFIG = OnchainWalletConfig(
            addressType = OnchainAddressType.NATIVE_SEGWIT,
            addressTypesToMonitor = emptyList(),
            onchainWalletAccounts = emptyList(),
            includeUntrustedPendingInSpendable = true,
        )
    }

    private lateinit var storeDir: File
    private val wallets = mutableListOf<OnchainWalletInterface>()

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        storeDir = File(context.cacheDir, "onchain-native-test-${UUID.randomUUID()}").apply { mkdirs() }
    }

    @After
    fun tearDown(): Unit = runBlocking {
        withTimeout(TIMEOUT) { wallets.forEach { runCatching { it.stop() } } }
        storeDir.deleteRecursively()
    }

    @Test
    fun addressesFollowTheBip84VectorAcrossAReopen(): Unit = runBlocking {
        withTimeout(TIMEOUT) {
            val first = openMainnet()
            val firstAddress = first.newAddressInfo()
            val change = first.addressInfoForTypeAtIndex(
                OnchainAddressType.NATIVE_SEGWIT,
                OnchainKeychainKind.INTERNAL,
                0u,
            )
            assertEquals(0uL, first.balance().totalSats)
            first.stop()
            assertFailsWith<OnchainWalletException.WalletStopped> { first.newAddressInfo() }

            val second = openMainnet()
            val secondAddress = second.newAddressInfo()
            second.stop()

            assertEquals(0u, firstAddress.index)
            assertEquals(FIRST_RECEIVE_ADDRESS, firstAddress.address)
            assertEquals(OnchainKeychainKind.EXTERNAL, firstAddress.keychain)
            assertEquals(FIRST_CHANGE_ADDRESS, change.address)
            assertEquals(1u, secondAddress.index)
            assertEquals(SECOND_RECEIVE_ADDRESS, secondAddress.address)
        }
    }

    @Test
    fun aStoreHasOneWalletAndIsDeletedOnlyAfterItsStop(): Unit = runBlocking {
        withTimeout(TIMEOUT) {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val core = OnchainWalletCore(context)
            assertTrue(core.storagePath(0).startsWith(context.noBackupFilesDir.path))
            assertFalse(core.storeExists(storeDir.path))
            val first = openWithAppNetwork(core)
            assertTrue(core.storeExists(storeDir.path))
            val firstAddress = first.newAddressInfo()

            assertFailsWith<OnchainWalletException.StoreInUse> { openWithAppNetwork(core) }
            assertFailsWith<OnchainWalletException.StoreInUse> { core.deleteStore(storeDir.path) }
            first.stop()

            val second = openWithAppNetwork(core)
            val secondAddress = second.newAddressInfo()
            second.stop()
            core.deleteStore(storeDir.path)
            assertFalse(core.storeExists(storeDir.path))
            val third = openWithAppNetwork(core)
            val thirdAddress = third.newAddressInfo()
            third.revealReceiveAddressesTo(OnchainAddressType.NATIVE_SEGWIT, 4u)
            val afterReveal = third.newAddressInfo()
            third.stop()

            assertEquals(0u, firstAddress.index)
            assertEquals(1u, secondAddress.index)
            assertNotEquals(firstAddress.address, secondAddress.address)
            assertEquals(0u, thirdAddress.index)
            assertEquals(firstAddress.address, thirdAddress.address)
            assertEquals(5u, afterReveal.index)
        }
    }

    /**
     * The import of ldk-node's indexes reveals up to the stored index with this call. The stored index is the last
     * address ldk-node revealed and not the next one, so the store's next address has to be the one after it.
     */
    @Test
    fun aRevealToTheIndexLdkNodeStoredTakesThatAddressAndTheNextOneFollowsIt(): Unit = runBlocking {
        withTimeout(TIMEOUT) {
            val first = openMainnet()
            first.revealReceiveAddressesToAccount(OnchainAddressType.NATIVE_SEGWIT, 0u, LDK_INDEX)
            val last = first.addressInfoForAccountAtIndex(
                OnchainAddressType.NATIVE_SEGWIT,
                0u,
                OnchainKeychainKind.EXTERNAL,
                LDK_INDEX,
            )
            // A second import of the same index changes nothing
            first.revealReceiveAddressesToAccount(OnchainAddressType.NATIVE_SEGWIT, 0u, LDK_INDEX)
            val next = first.newAddressInfoForAccount(OnchainAddressType.NATIVE_SEGWIT, 0u)
            first.stop()

            val second = openMainnet()
            val afterReopen = second.newAddressInfoForAccount(OnchainAddressType.NATIVE_SEGWIT, 0u)
            second.stop()

            assertEquals(LDK_LAST_REVEALED_ADDRESS, last.address)
            assertEquals(LDK_INDEX, last.index)
            assertEquals(LDK_INDEX + 1u, next.index)
            assertNotEquals(LDK_LAST_REVEALED_ADDRESS, next.address)
            assertEquals(LDK_INDEX + 2u, afterReopen.index)
        }
    }

    private suspend fun openMainnet(): OnchainWalletInterface = OnchainWallet.open(
        mnemonic = MNEMONIC,
        passphrase = null,
        network = Network.BITCOIN,
        config = CONFIG,
        electrumUrl = UNREACHABLE_ELECTRUM_URL,
        storagePath = storeDir.path,
    ).also { wallets += it }

    private suspend fun openWithAppNetwork(core: OnchainWalletCore): OnchainWalletInterface = core.open(
        mnemonic = MNEMONIC,
        passphrase = null,
        config = CONFIG,
        electrumUrl = UNREACHABLE_ELECTRUM_URL,
        storagePath = storeDir.path,
    ).also { wallets += it }
}
