package to.bitkit.data.backup

import com.synonym.vssclient.VssItem
import com.synonym.vssclient.VssMergeException
import com.synonym.vssclient.VssMergeHandler
import com.synonym.vssclient.VssMergeHandlerException
import com.synonym.vssclient.vssDeriveStoreId
import com.synonym.vssclient.vssMergeStored
import com.synonym.vssclient.vssPutMerged
import com.synonym.vssclient.vssStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.keychain.Keychain
import to.bitkit.env.Env
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VssBackupClientTest : BaseUnitTest() {

    private lateinit var sut: VssBackupClient

    private val keychain = mock<Keychain>()

    @Before
    fun setUp() = runBlocking {
        sut = VssBackupClient(
            ioDispatcher = testDispatcher,
            coordinator = VssClientCoordinator(),
            keychain = keychain,
        )
    }

    @Test
    fun `setup fails with MnemonicNotAvailableException when mnemonic is not available`() = test {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(null)

        val result = sut.setup()

        assertTrue(result.isFailure)
        assertIs<MnemonicNotAvailableException>(result.exceptionOrNull())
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
                "vssNewClientWithLnurlAuth" -> {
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
    fun `setup can be called multiple times when mnemonic not available`() = test {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(null)

        // Multiple calls should all fail with MnemonicNotAvailableException without crashing
        assertIs<MnemonicNotAvailableException>(sut.setup().exceptionOrNull())
        assertIs<MnemonicNotAvailableException>(sut.setup().exceptionOrNull())
        assertIs<MnemonicNotAvailableException>(sut.setup().exceptionOrNull())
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

            val result = sut.getObject("METADATA")

            assertTrue(result.isSuccess)
            assertNull(result.getOrNull())
        }
    }

    @Test
    fun `setupWithRetry succeeding after a failure leaves the client usable`() = test {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name))
            .thenReturn(null)
            .thenReturn(TEST_MNEMONIC)

        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            whenever(vssDeriveStoreId(Env.vssStoreIdPrefix, TEST_MNEMONIC, null))
                .thenReturn("captured-store")
            assertTrue(sut.setupWithRetry(baseDelayMs = 0L) {}.isSuccess)

            val item = VssItem("METADATA", byteArrayOf(), 1L)
            whenever(vssStore(any(), any())).thenReturn(item)

            assertEquals(item, sut.putObject("METADATA", byteArrayOf()).getOrNull())
        }
    }

    @Test
    fun `putMerged reports a copy merge cannot decode as undecodable`() = test {
        setUpClient()
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertSetup()
            whenever(vssPutMerged(any(), any(), any())).thenAnswer { call ->
                val handler = call.getArgument<VssMergeHandler>(2)
                assertFailsWith<VssMergeHandlerException.Undecodable> { handler.merge("old".toByteArray()) }
                2L
            }

            val result = sut.putMerged("ACTIVITY", seenVersion = 1, merge = { throw SerializationException("x") }) {
                "new".toByteArray()
            }

            assertEquals(2L, result.getOrNull())
        }
    }

    @Test
    fun `putMerged fails with the exception merge throws`() = test {
        setUpClient()
        val error = IllegalStateException("activity upload failed")
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertTrue(sut.setup().isSuccess)
            whenever(vssPutMerged(any(), any(), any())).thenAnswer { call ->
                val handler = call.getArgument<VssMergeHandler>(2)
                val failure = assertFailsWith<VssMergeHandlerException.Failed> { handler.merge("old".toByteArray()) }
                throw VssMergeException.Handler(failure.toString())
            }

            val result = sut.putMerged("METADATA", seenVersion = 1, merge = { throw error }) { "new".toByteArray() }

            // Admission copies the exception for stack-trace recovery, so its type and message identify it.
            val failure = result.exceptionOrNull()
            assertEquals(error::class, failure?.let { it::class })
            assertEquals(error.message, failure?.message)
        }
    }

    @Test
    fun `putMerged writes the value build returns and returns its version`() = test {
        setUpClient()
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertSetup()
            var written: String? = null
            whenever(vssPutMerged(any(), any(), any())).thenAnswer { call ->
                written = String(call.getArgument<VssMergeHandler>(2).build())
                7L
            }

            val result = sut.putMerged("METADATA", seenVersion = 6, merge = {}) { "new".toByteArray() }

            assertEquals(7L, result.getOrNull())
            assertEquals("new", written)
        }
    }

    @Test
    fun `putMerged fails with VssMergeConflict when another device keeps writing`() = test {
        setUpClient()
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertSetup()
            whenever(vssPutMerged(any(), any(), any())).thenThrow(VssMergeException.Conflict())

            val result = sut.putMerged("ACTIVITY", seenVersion = 1, merge = {}) { "own".toByteArray() }

            assertIs<VssMergeConflict>(result.exceptionOrNull())
        }
    }

    @Test
    fun `mergeStored fails with the exception merge throws for a copy it cannot decode`() = test {
        setUpClient()
        val error = SerializationException("x")
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertSetup()
            whenever(vssMergeStored(any(), any(), any())).thenAnswer { call ->
                val handler = call.getArgument<VssMergeHandler>(2)
                val failure = assertFailsWith<VssMergeHandlerException.Undecodable> {
                    handler.merge("old".toByteArray())
                }
                throw VssMergeException.Handler(failure.toString())
            }

            val result = sut.mergeStored("ACTIVITY", seenVersion = 1) { throw error }

            // Admission copies the exception for stack-trace recovery, so its type and message identify it.
            val failure = result.exceptionOrNull()
            assertEquals(error::class, failure?.let { it::class })
            assertEquals(error.message, failure?.message)
        }
    }

    @Test
    fun `mergeStored returns the version the client merged, or null with no stored copy`() = test {
        setUpClient()
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertTrue(sut.setup().isSuccess)
            whenever(vssMergeStored(eq("METADATA"), any(), any())).thenReturn(4L)
            whenever(vssMergeStored(eq("ACTIVITY"), any(), any())).thenReturn(null)

            assertEquals(4L, sut.mergeStored("METADATA", seenVersion = 3) {}.getOrThrow())
            assertNull(sut.mergeStored("ACTIVITY", seenVersion = 3) {}.getOrThrow())
        }
    }

    @Test
    fun `putMerged reports a build that throws IllegalArgumentException as failed, not undecodable`() = test {
        setUpClient()
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertTrue(sut.setup().isSuccess)
            whenever(vssPutMerged(any(), any(), any())).thenAnswer { call ->
                val handler = call.getArgument<VssMergeHandler>(2)
                val failure = assertFailsWith<VssMergeHandlerException.Failed> { handler.build() }
                throw VssMergeException.Handler(failure.toString())
            }

            val result = sut.putMerged("METADATA", seenVersion = 1, merge = {}) {
                throw IllegalArgumentException("bad snapshot")
            }

            assertIs<IllegalArgumentException>(result.exceptionOrNull())
        }
    }

    private suspend fun setUpClient() {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(TEST_MNEMONIC)
    }

    private suspend fun assertSetup() {
        whenever(vssDeriveStoreId(Env.vssStoreIdPrefix, TEST_MNEMONIC, null)).thenReturn("test-store-id")
        assertTrue(sut.setup().isSuccess)
    }

    companion object {
        private const val VSS_FFI_CLASS = "com.synonym.vssclient.Vss_rust_client_ffiKt"
        private const val TEST_MNEMONIC = "abandon abandon abandon abandon abandon abandon " +
            "abandon abandon abandon abandon abandon about"
    }
}
