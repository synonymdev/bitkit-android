package to.bitkit.data.backup

import org.junit.After
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import to.bitkit.data.keychain.Keychain
import to.bitkit.env.Env
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.ServiceError
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VssStoreIdProviderTest : BaseUnitTest() {

    private val keychain = mock<Keychain>()
    private val executor = Executors.newCachedThreadPool()

    private val derivations = CopyOnWriteArrayList<String>()

    @Volatile
    private var onDerive: () -> Unit = {}

    private val sut = VssStoreIdProvider(keychain) { prefix, mnemonic, passphrase ->
        derivations += mnemonic
        onDerive()
        storeId(prefix, mnemonic, passphrase)
    }

    @After
    fun tearDown() {
        executor.shutdownNow()
    }

    @Test
    fun `returns the cached id without deriving again`() {
        val first = sut.getVssStoreId(0, MNEMONIC_A, null)
        val second = sut.getVssStoreId(0, MNEMONIC_A, null)

        assertEquals(idOf(MNEMONIC_A), first)
        assertEquals(first, second)
        assertEquals(listOf(MNEMONIC_A), derivations)
        verifyNoInteractions(keychain)
    }

    @Test
    fun `a cached id is not returned for other secrets`() {
        sut.getVssStoreId(0, MNEMONIC_A, null)

        val first = sut.getVssStoreId(0, MNEMONIC_B, "secret")
        val second = sut.getVssStoreId(0, MNEMONIC_B, "secret")

        assertEquals(idOf(MNEMONIC_B, passphrase = "secret"), first)
        assertEquals(first, second)
        assertEquals(listOf(MNEMONIC_A, MNEMONIC_B), derivations)
    }

    @Test
    fun `a changed passphrase is derived again`() {
        val withoutPassphrase = sut.getVssStoreId(0, MNEMONIC_A, null)
        val withEmptyPassphrase = sut.getVssStoreId(0, MNEMONIC_A, "")
        val withPassphrase = sut.getVssStoreId(0, MNEMONIC_A, "secret")

        assertEquals(idOf(MNEMONIC_A), withoutPassphrase)
        assertEquals(idOf(MNEMONIC_A, passphrase = ""), withEmptyPassphrase)
        assertEquals(idOf(MNEMONIC_A, passphrase = "secret"), withPassphrase)
        assertEquals(3, derivations.size)
    }

    @Test
    fun `a clear waits for a derivation in flight and clears the id it cached`() {
        val derivation = blockFirstDerivation()

        val inFlight = executor.submit<String> { sut.getVssStoreId(0, MNEMONIC_A, null) }
        derivation.awaitStarted()
        val clear = startThread { sut.clearCache() }
        clear.awaitBlocked()
        derivation.release()
        clear.join(TIMEOUT_SECONDS * MILLIS_PER_SECOND)
        assertFalse(clear.isAlive)

        assertEquals(idOf(MNEMONIC_A), inFlight.await())
        assertEquals(idOf(MNEMONIC_A), sut.getVssStoreId(0, MNEMONIC_A, null))
        assertEquals(listOf(MNEMONIC_A, MNEMONIC_A), derivations)
    }

    @Test
    fun `getBackupWalletBinding is the SHA-256 hex of the store id`() {
        val pinned = VssStoreIdProvider(keychain) { _, _, _ -> "store-id-fixture" }
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name, 0)).thenReturn(MNEMONIC_A)

        assertEquals(
            "f08eb3442b225a1a778e1419fcfea5531e0c572794d5c1e27ea7b56d1e0eec46",
            pinned.getBackupWalletBinding(0),
        )
    }

    @Test
    fun `callers that arrive together derive once`() {
        val derivation = blockFirstDerivation()
        val secondId = AtomicReference<String>()

        val first = executor.submit<String> { sut.getVssStoreId(0, MNEMONIC_A, null) }
        derivation.awaitStarted()
        val second = startThread { secondId.set(sut.getVssStoreId(0, MNEMONIC_A, null)) }
        second.awaitBlocked()
        derivation.release()
        second.join(TIMEOUT_SECONDS * MILLIS_PER_SECOND)
        assertFalse(second.isAlive)

        assertEquals(idOf(MNEMONIC_A), first.await())
        assertEquals(idOf(MNEMONIC_A), secondId.get())
        assertEquals(listOf(MNEMONIC_A), derivations)
    }

    @Test
    fun `a failed derivation caches nothing and the next call derives again`() {
        onDerive = { error("derivation failed") }
        assertFailsWith<IllegalStateException> { sut.getVssStoreId(0, MNEMONIC_A, null) }
        onDerive = {}

        assertEquals(idOf(MNEMONIC_A), sut.getVssStoreId(0, MNEMONIC_A, null))
        assertEquals(listOf(MNEMONIC_A, MNEMONIC_A), derivations)
    }

    @Test
    fun `getBackupWalletBinding throws without deriving when the indexed wallet is not the current one`() {
        stubWallet(MNEMONIC_A)
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name, 1)).thenReturn(MNEMONIC_B)

        assertFailsWith<IllegalStateException> { sut.getBackupWalletBinding(1) }
        assertTrue(derivations.isEmpty())
    }

    @Test
    fun `getBackupWalletBinding throws when the keychain holds no indexed mnemonic`() {
        assertFailsWith<ServiceError.MnemonicNotFound> { sut.getBackupWalletBinding(0) }
        assertTrue(derivations.isEmpty())
    }

    @Test
    fun `getBackupWalletBinding reads only the indexed entries for the current index and derives once`() {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name, 0)).thenReturn(MNEMONIC_A)

        assertEquals(sut.getBackupWalletBinding(0), sut.getBackupWalletBinding(0))

        assertEquals(listOf(MNEMONIC_A), derivations)
        verify(keychain, never()).loadString(Keychain.Key.BIP39_MNEMONIC.name)
        verify(keychain, never()).loadString(Keychain.Key.BIP39_PASSPHRASE.name)
    }

    @Test
    fun `getBackupWalletBinding accepts another index that holds the current wallet`() {
        stubWallet(MNEMONIC_A, passphrase = "secret")
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name, 1)).thenReturn(MNEMONIC_A)
        whenever(keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name, 1)).thenReturn("secret")

        sut.getBackupWalletBinding(1)

        assertEquals(listOf(MNEMONIC_A), derivations)
    }

    private fun stubWallet(mnemonic: String?, passphrase: String? = null) {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(mnemonic)
        whenever(keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)).thenReturn(passphrase)
    }

    private fun startThread(block: () -> Unit) = Thread(block).apply {
        isDaemon = true
        start()
    }

    private fun Thread.awaitBlocked() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)
        while (state != Thread.State.BLOCKED) {
            check(System.nanoTime() < deadline) { "Thread never blocked on the provider" }
            Thread.sleep(POLL_MILLIS)
        }
    }

    private fun blockFirstDerivation(): BlockedDerivation {
        val blocked = BlockedDerivation()
        onDerive = {
            if (blocked.started.count == 1L) {
                blocked.started.countDown()
                check(blocked.released.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "Derivation was never released" }
            }
        }
        return blocked
    }

    private class BlockedDerivation {
        val started = CountDownLatch(1)
        val released = CountDownLatch(1)

        fun awaitStarted() = check(started.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "Derivation never started" }

        fun release() = released.countDown()
    }

    private fun <T> Future<T>.await(): T = get(TIMEOUT_SECONDS, TimeUnit.SECONDS)

    private fun idOf(mnemonic: String, passphrase: String? = null) =
        storeId(Env.vssStoreIdPrefix, mnemonic, passphrase)

    companion object {
        private const val TIMEOUT_SECONDS = 10L
        private const val MILLIS_PER_SECOND = 1_000L
        private const val POLL_MILLIS = 5L
        private const val MNEMONIC_A = "abandon abandon abandon abandon abandon abandon " +
            "abandon abandon abandon abandon abandon about"
        private const val MNEMONIC_B = "legal winner thank year wave sausage worth useful legal winner thank yellow"

        private fun storeId(prefix: String, mnemonic: String, passphrase: String?): String =
            "$prefix|${mnemonic.hashCode()}|${passphrase ?: "<none>"}"
    }
}
