package to.bitkit.data.backup

import com.synonym.vssclient.VssItem
import com.synonym.vssclient.VssMergeException
import com.synonym.vssclient.VssMergeHandler
import com.synonym.vssclient.VssMergeHandlerException
import com.synonym.vssclient.VssMerged
import com.synonym.vssclient.vssMergeStored
import com.synonym.vssclient.vssPutMerged
import com.synonym.vssclient.vssStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.keychain.Keychain
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class VssBackupClientTest : BaseUnitTest() {

    private lateinit var sut: VssBackupClient

    private val vssStoreIdProvider = mock<VssStoreIdProvider>()
    private val keychain = mock<Keychain>()

    @Before
    fun setUp() = runBlocking {
        sut = VssBackupClient(
            ioDispatcher = testDispatcher,
            vssStoreIdProvider = vssStoreIdProvider,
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
    fun `setup does not call vssStoreIdProvider when mnemonic is not available`() = test {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(null)

        sut.setup()

        verify(vssStoreIdProvider, never()).getVssStoreId(any(), any(), anyOrNull())
    }

    @Test
    fun `setup checks mnemonic before proceeding with vss initialization`() = test {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(TEST_MNEMONIC)
        whenever(vssStoreIdProvider.getVssStoreId(any(), any(), anyOrNull())).thenReturn("test-store-id")

        // Setup will fail on native VSS calls, but we verify we passed the mnemonic check
        runCatching { sut.setup() }

        verify(vssStoreIdProvider).getVssStoreId(any(), eq(TEST_MNEMONIC), anyOrNull())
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
        whenever(vssStoreIdProvider.getVssStoreId(any(), any(), anyOrNull())).thenReturn("test-store-id")

        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertTrue(sut.setup().isSuccess)

            val result = sut.getObject("METADATA")

            assertTrue(result.isSuccess)
            assertNull(result.getOrNull())
        }
    }

    @Test
    fun `setup that a reset overtakes fails and the next setup builds the client again`() = test {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(TEST_MNEMONIC)
        whenever(vssStoreIdProvider.getVssStoreId(any(), any(), anyOrNull())).thenAnswer {
            sut.reset()
            "wiped-store-id"
        }

        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertIs<VssSetupSuperseded>(sut.setup().exceptionOrNull())

            whenever(vssStoreIdProvider.getVssStoreId(any(), any(), anyOrNull())).thenReturn("test-store-id")
            assertTrue(sut.setup().isSuccess)
            assertTrue(sut.setup().isSuccess)
        }
        verify(vssStoreIdProvider, times(2)).getVssStoreId(eq(0), eq(TEST_MNEMONIC), anyOrNull())
    }

    @Test
    fun `setupWithRetry retries a setup that a reset overtook`() = test {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(TEST_MNEMONIC)
        whenever(vssStoreIdProvider.getVssStoreId(any(), any(), anyOrNull()))
            .thenAnswer {
                sut.reset()
                "wiped-store-id"
            }
            .thenReturn("test-store-id")

        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertTrue(sut.setupWithRetry(baseDelayMs = 0L) {}.isSuccess)
        }
        verify(vssStoreIdProvider, times(2)).getVssStoreId(eq(0), eq(TEST_MNEMONIC), anyOrNull())
    }

    @Test
    fun `reset clears the store id cache`() {
        sut.reset()

        verify(vssStoreIdProvider).clearCache()
    }

    @Test
    fun `setupWithRetry returns the last error when every setup is overtaken by a reset`() = test {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(TEST_MNEMONIC)
        whenever(vssStoreIdProvider.getVssStoreId(any(), any(), anyOrNull())).thenAnswer {
            sut.reset()
            "wiped-store-id"
        }

        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            val result = sut.setupWithRetry(maxAttempts = 3, baseDelayMs = 0L) {}

            assertIs<VssSetupSuperseded>(result.exceptionOrNull())
        }
        verify(vssStoreIdProvider, times(3)).getVssStoreId(eq(0), eq(TEST_MNEMONIC), anyOrNull())
    }

    @Test
    fun `setupWithRetry succeeding after a failure leaves the client usable`() = test {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name))
            .thenReturn(null)
            .thenReturn(TEST_MNEMONIC)
        whenever(vssStoreIdProvider.getVssStoreId(any(), any(), anyOrNull())).thenReturn("test-store-id")

        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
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
            assertTrue(sut.setup().isSuccess)
            whenever(vssPutMerged(any(), any(), anyOrNull(), any())).thenAnswer { call ->
                val handler = call.getArgument<VssMergeHandler>(3)
                assertFailsWith<VssMergeHandlerException.Undecodable> { handler.merge("old".toByteArray()) }
                VssMerged(2L, byteArrayOf())
            }

            val result = sut.putMerged(
                "ACTIVITY",
                seen = MergedCopy(1),
                merge = { throw SerializationException("x") }
            ) {
                "new".toByteArray()
            }

            assertEquals(2L, result.getOrNull()?.version)
        }
    }

    @Test
    fun `putMerged reports a copy the merge rules cannot decode as undecodable`() = test {
        setUpClient()
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertTrue(sut.setup().isSuccess)
            whenever(vssPutMerged(any(), any(), anyOrNull(), any())).thenAnswer { call ->
                val handler = call.getArgument<VssMergeHandler>(3)
                assertFailsWith<VssMergeHandlerException.Undecodable> { handler.merge("[1]".toByteArray()) }
                VssMerged(2L, byteArrayOf())
            }

            val result = sut.putMerged(
                "WALLET",
                seen = MergedCopy(1),
                merge = { throw VssMergeHandlerException.Undecodable("The backup is not a JSON object") }
            ) {
                "new".toByteArray()
            }

            assertEquals(2L, result.getOrNull()?.version)
        }
    }

    @Test
    fun `putMerged fails with the exception merge throws`() = test {
        setUpClient()
        val error = IllegalStateException("activity upload failed")
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertTrue(sut.setup().isSuccess)
            whenever(vssPutMerged(any(), any(), anyOrNull(), any())).thenAnswer { call ->
                val handler = call.getArgument<VssMergeHandler>(3)
                val failure = assertFailsWith<VssMergeHandlerException.Failed> { handler.merge("old".toByteArray()) }
                throw VssMergeException.Handler(failure.toString())
            }

            val result = sut.putMerged(
                "METADATA",
                seen = MergedCopy(1),
                merge = { throw error }
            ) { "new".toByteArray() }

            assertSame(error, result.exceptionOrNull())
        }
    }

    @Test
    fun `putMerged writes the value build returns and returns its version`() = test {
        setUpClient()
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertTrue(sut.setup().isSuccess)
            var written: String? = null
            whenever(vssPutMerged(any(), any(), anyOrNull(), any())).thenAnswer { call ->
                written = String(call.getArgument<VssMergeHandler>(3).build())
                VssMerged(7L, byteArrayOf(0x0f))
            }

            val result = sut.putMerged("METADATA", seen = MergedCopy(6), merge = {}) { "new".toByteArray() }

            assertEquals(MergedCopy(7L, "0f"), result.getOrNull())
            assertEquals("new", written)
        }
    }

    @Test
    fun `putMerged passes the saved version and digest to the client`() = test {
        setUpClient()
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertTrue(sut.setup().isSuccess)
            var passed: Pair<Long, List<Byte>?>? = null
            whenever(vssPutMerged(any(), any(), anyOrNull(), any())).thenAnswer { call ->
                passed = call.getArgument<Long>(1) to call.getArgument<ByteArray?>(2)?.toList()
                VssMerged(7L, byteArrayOf())
            }

            sut.putMerged("METADATA", seen = MergedCopy(6, "0fa0"), merge = {}) { "new".toByteArray() }

            assertEquals(6L to listOf<Byte>(0x0f, 0xa0.toByte()), passed)
        }
    }

    @Test
    fun `a copy's digest is the hex SHA-256 of its bytes`() {
        assertEquals(
            MergedCopy(3, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"),
            MergedCopy.of("abc".toByteArray(), 3),
        )
    }

    @Test
    fun `putMerged fails with VssMergeConflict when another device keeps writing`() = test {
        setUpClient()
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertTrue(sut.setup().isSuccess)
            whenever(vssPutMerged(any(), any(), anyOrNull(), any())).thenThrow(VssMergeException.Conflict())

            val result = sut.putMerged("ACTIVITY", seen = MergedCopy(1), merge = {}) { "own".toByteArray() }

            assertIs<VssMergeConflict>(result.exceptionOrNull())
        }
    }

    @Test
    fun `mergeStored fails with the exception merge throws for a copy it cannot decode`() = test {
        setUpClient()
        val error = SerializationException("x")
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertTrue(sut.setup().isSuccess)
            whenever(vssMergeStored(any(), any(), anyOrNull(), any())).thenAnswer { call ->
                val handler = call.getArgument<VssMergeHandler>(3)
                val failure = assertFailsWith<VssMergeHandlerException.Undecodable> {
                    handler.merge("old".toByteArray())
                }
                throw VssMergeException.Handler(failure.toString())
            }

            val result = sut.mergeStored("ACTIVITY", seen = MergedCopy(1)) { throw error }

            assertSame(error, result.exceptionOrNull())
        }
    }

    @Test
    fun `mergeStored returns the version the client merged, or null with no stored copy`() = test {
        setUpClient()
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertTrue(sut.setup().isSuccess)
            whenever(
                vssMergeStored(eq("METADATA"), any(), anyOrNull(), any())
            ).thenReturn(VssMerged(4L, byteArrayOf(0xab.toByte())))
            whenever(vssMergeStored(eq("ACTIVITY"), any(), anyOrNull(), any())).thenReturn(null)

            assertEquals(MergedCopy(4L, "ab"), sut.mergeStored("METADATA", seen = MergedCopy(3)) {}.getOrThrow())
            assertNull(sut.mergeStored("ACTIVITY", seen = MergedCopy(3)) {}.getOrThrow())
        }
    }

    @Test
    fun `putMerged reports a build that throws IllegalArgumentException as failed, not undecodable`() = test {
        setUpClient()
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertTrue(sut.setup().isSuccess)
            whenever(vssPutMerged(any(), any(), anyOrNull(), any())).thenAnswer { call ->
                val handler = call.getArgument<VssMergeHandler>(3)
                val failure = assertFailsWith<VssMergeHandlerException.Failed> { handler.build() }
                throw VssMergeException.Handler(failure.toString())
            }

            val result = sut.putMerged("METADATA", seen = MergedCopy(1), merge = {}) {
                throw IllegalArgumentException("bad snapshot")
            }

            assertIs<IllegalArgumentException>(result.exceptionOrNull())
        }
    }

    private suspend fun setUpClient() {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(TEST_MNEMONIC)
        whenever(vssStoreIdProvider.getVssStoreId(any(), any(), anyOrNull())).thenReturn("test-store-id")
    }

    companion object {
        private const val VSS_FFI_CLASS = "com.synonym.vssclient.Vss_rust_client_ffiKt"
        private const val TEST_MNEMONIC = "abandon abandon abandon abandon abandon abandon " +
            "abandon abandon abandon abandon abandon about"
    }
}
