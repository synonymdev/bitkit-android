package to.bitkit.services

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.synonym.bitkitcore.OnchainAddressType
import com.synonym.bitkitcore.OnchainWalletConfig
import com.synonym.bitkitcore.OnchainWalletException
import com.synonym.bitkitcore.OnchainWalletInterface
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import to.bitkit.onchain.OnchainCreatedMark
import to.bitkit.onchain.OnchainWalletCore
import to.bitkit.test.annotations.CoreServiceIntegration
import to.bitkit.test.annotations.DeviceIntegration
import java.io.File
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The files beside the on-chain wallet on the file system of a real no-backup directory: the created mark, whose
 * directory is flushed at every write and delete, and the move of another wallet's store. Each test has a directory of
 * its own in there, so no wallet of the app is read or changed. It needs no server and no funds.
 */
@RunWith(AndroidJUnit4::class)
@DeviceIntegration
@CoreServiceIntegration
class OnchainWalletFilesDeviceTest {
    private companion object {
        // The public test seeds of BIP 39
        const val MNEMONIC =
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        const val OTHER_MNEMONIC = "legal winner thank year wave sausage worth useful legal winner thank yellow"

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

    private lateinit var root: File
    private lateinit var context: Context
    private val wallets = mutableListOf<OnchainWalletInterface>()

    @Before
    fun setUp() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        root = File(app.noBackupFilesDir, "onchain-files-test-${UUID.randomUUID()}").apply { mkdirs() }
        context = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir(): File = root
        }
    }

    @After
    fun tearDown(): Unit = runBlocking {
        withTimeout(TIMEOUT) { wallets.forEach { runCatching { it.stop() } } }
        root.deleteRecursively()
    }

    @Test
    fun aCreatedMarkIsWrittenFoundAndDeletedWithItsDirectoryFlushed() {
        // Before there is a directory, as at the first open after an update
        OnchainCreatedMark(context).delete(0)

        OnchainCreatedMark(context).write(0, MNEMONIC, passphrase = null)
        // Another object, as after a restart of the app
        assertTrue(OnchainCreatedMark(context).matches(0, MNEMONIC, passphrase = ""))
        assertFalse(OnchainCreatedMark(context).matches(0, OTHER_MNEMONIC, passphrase = null))
        assertEquals(listOf(64L), markFiles().map { it.length() })

        // A second write takes the place of the first
        OnchainCreatedMark(context).write(0, OTHER_MNEMONIC, passphrase = "secret")
        assertTrue(OnchainCreatedMark(context).matches(0, OTHER_MNEMONIC, passphrase = "secret"))
        assertFalse(OnchainCreatedMark(context).matches(0, MNEMONIC, passphrase = null))

        OnchainCreatedMark(context).delete(0)
        // Every open deletes it again, with the directory there and nothing in it
        OnchainCreatedMark(context).delete(0)
        assertFalse(OnchainCreatedMark(context).matches(0, OTHER_MNEMONIC, passphrase = "secret"))
        assertEquals(emptyList(), markFiles())
    }

    @Test
    fun aStoreOfAnotherSeedIsMovedAsideAndANewOneOpens(): Unit = runBlocking {
        withTimeout(TIMEOUT) {
            val core = OnchainWalletCore(context)
            val path = core.storagePath(0)
            val other = open(core, OTHER_MNEMONIC)
            other.newAddressInfo()
            other.stop()
            assertFailsWith<OnchainWalletException.SeedMismatch> { open(core, MNEMONIC) }

            core.moveStoreAside(path)
            assertFalse(core.storeExists(path))
            val own = open(core, MNEMONIC)
            assertEquals(0u, own.newAddressInfo().index)
            own.stop()

            // The wallet's own store stays when the moved one goes
            core.deleteMovedStore(path)
            assertTrue(core.storeExists(path))
            core.deleteStore(path)
            assertEquals(emptyList(), File(path).listFiles().orEmpty().filter { it.name.contains(".sqlite") })
        }
    }

    private fun markFiles(): List<File> =
        File(root, "onchain-created").walkTopDown().filter { it.isFile }.toList()

    private suspend fun open(core: OnchainWalletCore, mnemonic: String): OnchainWalletInterface = core.open(
        mnemonic = mnemonic,
        passphrase = null,
        config = CONFIG,
        electrumUrl = UNREACHABLE_ELECTRUM_URL,
        storagePath = core.storagePath(0),
    ).also { wallets += it }
}
