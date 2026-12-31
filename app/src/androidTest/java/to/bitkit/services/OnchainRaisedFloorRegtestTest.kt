package to.bitkit.services

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.synonym.bitkitcore.Network
import com.synonym.bitkitcore.OnchainAddressType
import com.synonym.bitkitcore.OnchainKeychainKind
import com.synonym.bitkitcore.OnchainWallet
import com.synonym.bitkitcore.OnchainWalletConfig
import com.synonym.bitkitcore.OnchainWalletInterface
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import to.bitkit.onchain.OnchainWalletCore
import to.bitkit.test.LocalRegtest
import to.bitkit.test.annotations.CoreServiceIntegration
import to.bitkit.test.annotations.DeviceIntegration
import java.io.File
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What one sync of bitkit-core finds after the receive addresses were revealed further: the app rests on it when
 * another phone's reservation raises a floor. It needs the local regtest stack of bitkit-docker, so it only runs with
 * the instrumentation argument `onchainRegtestElectrum`, the address of the stack's Electrum server as the device
 * reaches it, such as `tcp://10.0.2.2:60001`. The seed is new and the store is under the cache directory.
 */
@RunWith(AndroidJUnit4::class)
@DeviceIntegration
@CoreServiceIntegration
class OnchainRaisedFloorRegtestTest {
    private companion object {
        const val WIDEST_STOP_GAP = 1_000u
        val TIMEOUT = 5.minutes
        val POLL_INTERVAL = 1.seconds
        val TYPE = OnchainAddressType.NATIVE_SEGWIT
        val CONFIG = OnchainWalletConfig(
            addressType = TYPE,
            addressTypesToMonitor = emptyList(),
            onchainWalletAccounts = emptyList(),
            includeUntrustedPendingInSpendable = true,
        )
    }

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val core = OnchainWalletCore(context)
    private lateinit var electrumUrl: String
    private lateinit var storeDir: File
    private var wallet: OnchainWalletInterface? = null

    @Before
    fun setUp() {
        val url = InstrumentationRegistry.getArguments().getString("onchainRegtestElectrum")
        assumeTrue("Pass -e onchainRegtestElectrum <url> to run against a local regtest", url != null)
        electrumUrl = checkNotNull(url)
        storeDir = File(context.cacheDir, "onchain-regtest-${UUID.randomUUID()}").apply { mkdirs() }
    }

    @After
    fun tearDown(): Unit = runBlocking {
        wallet?.let { runCatching { it.stop() } }
        if (::storeDir.isInitialized) storeDir.deleteRecursively()
    }

    @Test
    fun oneSyncAfterARevealFindsWhatWasPaidUpToItAnd25Beyond(): Unit = runBlocking {
        withTimeout(TIMEOUT) {
            val wallet = OnchainWallet.open(
                mnemonic = OnchainService().generateMnemonic(),
                passphrase = null,
                network = Network.REGTEST,
                config = CONFIG,
                electrumUrl = electrumUrl,
                storagePath = storeDir.path,
            ).also { wallet = it }
            wallet.fullScan(WIDEST_STOP_GAP)
            wallet.revealReceiveAddressesToAccount(TYPE, 0u, 3u)

            // Another phone with this seed handed these out
            val paid = mapOf(7u to 10_000uL, 30u to 20_000uL, 60u to 40_000uL)
            val addresses = paid.mapKeys { (index, _) ->
                wallet.addressInfoForAccountAtIndex(TYPE, 0u, OnchainKeychainKind.EXTERNAL, index).address
            }
            addresses.forEach { (address, sats) -> LocalRegtest.deposit(address, sats) }
            LocalRegtest.mine(1u)
            addresses.forEach { (address, sats) ->
                while (core.addressBalanceSats(address, electrumUrl) < sats) delay(POLL_INTERVAL)
            }

            wallet.revealReceiveAddressesToAccount(TYPE, 0u, 20u)
            wallet.sync()

            assertEquals(30_000uL, wallet.balance().totalSats, "7 and 30 are found, 60 is not")
            assertEquals(31u, wallet.newAddressInfoForAccount(TYPE, 0u).index)
        }
    }
}
