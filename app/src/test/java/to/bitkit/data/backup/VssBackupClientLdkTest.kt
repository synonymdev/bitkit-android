package to.bitkit.data.backup

import com.synonym.vssclient.LdkOnchainIndexState
import com.synonym.vssclient.LdkOnchainRevealIndex
import com.synonym.vssclient.VssException
import com.synonym.vssclient.vssDeriveStoreId
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.keychain.Keychain
import to.bitkit.env.Env
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class VssBackupClientLdkTest : BaseUnitTest() {

    private lateinit var sut: VssBackupClientLdk

    private val keychain = mock<Keychain>()

    @Before
    fun setUp() = runBlocking {
        sut = VssBackupClientLdk(
            ioDispatcher = testDispatcher,
            coordinator = VssClientCoordinator(),
            keychain = keychain,
        )
    }

    @Test
    fun `setup derives store id from the same captured credentials as the signer`() = test {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(TEST_MNEMONIC)
        whenever(keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)).thenReturn("test-passphrase")
        var setupArguments: List<Any?>? = null
        var deriveArguments: List<Any?>? = null
        mockStatic(Class.forName(VSS_FFI_CLASS)) { invocation ->
            when (invocation.method.name) {
                "vssDeriveStoreId" -> {
                    deriveArguments = invocation.arguments.toList()
                    "captured-store"
                }
                "vssNewLdkClientWithLnurlAuth" -> {
                    setupArguments = invocation.arguments.take(5)
                    null
                }
                else -> null
            }
        }.use {
            assertTrue(sut.setup().isSuccess)
            assertEquals(listOf(Env.vssStoreIdPrefix, TEST_MNEMONIC, "test-passphrase"), deriveArguments)
            assertEquals(
                listOf(Env.vssServerUrl, "captured-store", TEST_MNEMONIC, "test-passphrase", Env.lnurlAuthServerUrl),
                setupArguments,
            )
        }
    }

    @Test
    fun `setup succeeding after a failure leaves the client usable`() = test {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(null)
        assertIs<MnemonicNotAvailableException>(sut.setup().exceptionOrNull())

        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(TEST_MNEMONIC)

        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            whenever(vssDeriveStoreId(Env.vssStoreIdPrefix, TEST_MNEMONIC, null))
                .thenReturn("captured-store")
            assertTrue(sut.setup().isSuccess)

            val result = sut.getObject("key")

            assertTrue(result.isSuccess)
            assertNull(result.getOrNull())
        }
    }

    @Test
    fun `the read of ldk-node's indexes sets the client up and passes on what it is given`() = test {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(TEST_MNEMONIC)
        val answer = listOf(
            LdkOnchainRevealIndex("native_segwit", LdkOnchainIndexState.Read(30u, 12u, null)),
            LdkOnchainRevealIndex("taproot", LdkOnchainIndexState.Absent),
        )
        val calls = mutableListOf<String>()
        var arguments: List<Any?>? = null
        mockStatic(Class.forName(VSS_FFI_CLASS)) { invocation ->
            calls += invocation.method.name
            when (invocation.method.name) {
                "vssDeriveStoreId" -> "captured-store"
                "vssLdkOnchainRevealIndexes" -> {
                    arguments = invocation.arguments.take(3)
                    answer
                }

                else -> null
            }
        }.use {
            val result = sut.ldkOnchainRevealIndexes(listOf("native_segwit", "taproot"), TEST_MNEMONIC, "passphrase")

            assertEquals(answer, result.getOrThrow())
            assertEquals(listOf(listOf("native_segwit", "taproot"), TEST_MNEMONIC, "passphrase"), arguments)
            // Nothing but the setup and the read: the call writes and deletes nothing
            assertEquals(
                listOf("vssDeriveStoreId", "vssNewLdkClientWithLnurlAuth", "vssLdkOnchainRevealIndexes"),
                calls,
            )
        }
    }

    @Test
    fun `a failed read of ldk-node's indexes is returned as it is`() = test {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(TEST_MNEMONIC)
        val failure = VssException.InvalidData("could not decrypt ldk-node's schema version")
        mockStatic(Class.forName(VSS_FFI_CLASS)) { invocation ->
            when (invocation.method.name) {
                "vssDeriveStoreId" -> "captured-store"
                "vssLdkOnchainRevealIndexes" -> throw failure
                else -> null
            }
        }.use {
            val result = sut.ldkOnchainRevealIndexes(listOf("native_segwit"), TEST_MNEMONIC, null)

            assertSame(failure, result.exceptionOrNull())
        }
    }

    companion object {
        private const val VSS_FFI_CLASS = "com.synonym.vssclient.Vss_rust_client_ffiKt"
        private const val TEST_MNEMONIC = "abandon abandon abandon abandon abandon abandon " +
            "abandon abandon abandon abandon abandon about"
    }
}
