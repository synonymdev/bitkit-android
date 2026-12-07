package to.bitkit.data.backup

import com.synonym.vssclient.ConditionalKeyValue
import com.synonym.vssclient.ConditionalWriteException
import com.synonym.vssclient.KeyVersion
import com.synonym.vssclient.VssException
import com.synonym.vssclient.VssItem
import com.synonym.vssclient.vssGet
import com.synonym.vssclient.vssListKeys
import com.synonym.vssclient.vssPutConditional
import com.synonym.vssclient.vssStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.keychain.Keychain
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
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

        verify(vssStoreIdProvider, never()).getVssStoreId(any())
    }

    @Test
    fun `setup checks mnemonic before proceeding with vss initialization`() = test {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(TEST_MNEMONIC)
        whenever(vssStoreIdProvider.getVssStoreId(any())).thenReturn("test-store-id")

        // Setup will fail on native VSS calls, but we verify we passed the mnemonic check
        runCatching { sut.setup() }

        verify(vssStoreIdProvider).getVssStoreId(any())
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
        whenever(vssStoreIdProvider.getVssStoreId(any())).thenReturn("test-store-id")

        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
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
        whenever(vssStoreIdProvider.getVssStoreId(any())).thenReturn("test-store-id")

        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertTrue(sut.setupWithRetry(baseDelayMs = 0L) {}.isSuccess)

            val item = VssItem("METADATA", byteArrayOf(), 1L)
            whenever(vssStore(any(), any())).thenReturn(item)

            assertEquals(item, sut.putObject("METADATA", byteArrayOf()).getOrNull())
        }
    }

    @Test
    fun `putMerged merges a copy another device stores meanwhile before writing over it`() = test {
        setUpClient()
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertTrue(sut.setup().isSuccess)
            var stored = VssItem("ACTIVITY", "b1".toByteArray(), 1L)
            whenever(vssGet(any())).thenAnswer { stored }
            whenever(vssListKeys(anyOrNull())).thenAnswer { listOf(KeyVersion(stored.key, stored.version)) }
            whenever(vssPutConditional(any())).thenAnswer { call ->
                val item = call.getArgument<List<ConditionalKeyValue>>(0).single()
                if (stored.version == 1L) stored = VssItem("ACTIVITY", "b2".toByteArray(), 2L)
                if (item.expectedVersion != stored.version) throw ConditionalWriteException.Conflict()
                stored = VssItem(item.key, item.value, item.expectedVersion + 1)
                listOf(KeyVersion(item.key, stored.version))
            }
            val merged = mutableListOf<String>()

            val result = sut.putMerged("ACTIVITY", seenVersion = 0, merge = { merged += String(it) }) {
                "a+${merged.joinToString("+")}".toByteArray()
            }

            assertEquals(3L, result.getOrNull())
            assertEquals(listOf("b1", "b2"), merged)
            assertEquals("a+b1+b2", String(stored.value))
        }
    }

    @Test
    fun `putMerged does not download the copy this device last wrote`() = test {
        setUpClient()
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertTrue(sut.setup().isSuccess)
            whenever(vssListKeys(anyOrNull())).thenReturn(listOf(KeyVersion("METADATA", 5L)))
            whenever(vssGet(any())).thenThrow(IllegalStateException("downloaded own copy"))
            whenever(vssPutConditional(any())).thenAnswer { call ->
                val item = call.getArgument<List<ConditionalKeyValue>>(0).single()
                listOf(KeyVersion(item.key, item.expectedVersion + 1))
            }

            val result = sut.putMerged("METADATA", seenVersion = 5, merge = { error("merged own copy") }) {
                "new".toByteArray()
            }

            assertEquals(6L, result.getOrNull())
        }
    }

    @Test
    fun `putMerged gives up when another device keeps writing`() = test {
        setUpClient()
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertTrue(sut.setup().isSuccess)
            whenever(vssGet(any())).thenReturn(VssItem("ACTIVITY", "other".toByteArray(), 1L))
            whenever(vssListKeys(anyOrNull())).thenReturn(listOf(KeyVersion("ACTIVITY", 1L)))
            whenever(vssPutConditional(any())).thenThrow(ConditionalWriteException.Conflict())

            val result = sut.putMerged("ACTIVITY", seenVersion = 1, merge = {}) { "own".toByteArray() }

            assertTrue(result.exceptionOrNull() is VssMergeConflict)
        }
    }

    @Test
    fun `putMerged merges a copy at version one even when this device last saw it`() = test {
        setUpClient()
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertTrue(sut.setup().isSuccess)
            whenever(vssGet(any())).thenReturn(VssItem("METADATA", "legacy".toByteArray(), 1L))
            whenever(vssListKeys(anyOrNull())).thenReturn(listOf(KeyVersion("METADATA", 1L)))
            whenever(vssPutConditional(any())).thenAnswer { call ->
                val item = call.getArgument<List<ConditionalKeyValue>>(0).single()
                listOf(KeyVersion(item.key, item.expectedVersion + 1))
            }
            val merged = mutableListOf<String>()

            sut.putMerged("METADATA", seenVersion = 1, merge = { merged += String(it) }) { "new".toByteArray() }

            assertEquals(listOf("legacy"), merged)
        }
    }

    @Test
    fun `putMerged writes over a copy this build cannot decode`() = test {
        setUpClient()
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertTrue(sut.setup().isSuccess)
            whenever(vssGet(any())).thenReturn(VssItem("ACTIVITY", "newer".toByteArray(), 4L))
            whenever(vssListKeys(anyOrNull())).thenReturn(listOf(KeyVersion("ACTIVITY", 4L)))
            whenever(vssPutConditional(any())).thenAnswer { call ->
                val item = call.getArgument<List<ConditionalKeyValue>>(0).single()
                listOf(KeyVersion(item.key, item.expectedVersion + 1))
            }

            val result = sut.putMerged("ACTIVITY", seenVersion = 2, merge = { throw SerializationException("x") }) {
                "own".toByteArray()
            }

            assertEquals(5L, result.getOrNull())
        }
    }

    @Test
    fun `putMerged writes over a copy this build cannot read at its listed version`() = test {
        setUpClient()
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertTrue(sut.setup().isSuccess)
            whenever(vssGet(any())).thenThrow(VssException.GetException("undecryptable"))
            whenever(vssListKeys(anyOrNull())).thenReturn(listOf(KeyVersion("ACTIVITY", 7L)))
            whenever(vssPutConditional(any())).thenAnswer { call ->
                val item = call.getArgument<List<ConditionalKeyValue>>(0).single()
                listOf(KeyVersion(item.key, item.expectedVersion + 1))
            }

            val result = sut.putMerged("ACTIVITY", seenVersion = 2, merge = { error("merged unreadable copy") }) {
                "own".toByteArray()
            }

            assertEquals(8L, result.getOrNull())
        }
    }

    @Test
    fun `putMerged merges a copy another device wrote after the version was listed`() = test {
        setUpClient()
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertTrue(sut.setup().isSuccess)
            whenever(vssGet(any())).thenReturn(VssItem("ACTIVITY", "from-b".toByteArray(), 8L))
            whenever(vssListKeys(anyOrNull())).thenReturn(listOf(KeyVersion("ACTIVITY", 7L)))
            whenever(vssPutConditional(any())).thenAnswer { call ->
                val item = call.getArgument<List<ConditionalKeyValue>>(0).single()
                listOf(KeyVersion(item.key, item.expectedVersion + 1))
            }
            val merged = mutableListOf<String>()

            val result = sut.putMerged("ACTIVITY", seenVersion = 2, merge = { merged += String(it) }) {
                "own".toByteArray()
            }

            assertEquals(listOf("from-b"), merged)
            assertEquals(9L, result.getOrNull())
        }
    }

    @Test
    fun `putMerged retried after an unknown outcome does not merge back this device's own upload`() = test {
        setUpClient()
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertTrue(sut.setup().isSuccess)
            var stored = VssItem("METADATA", "tags:a,b".toByteArray(), 2L)
            whenever(vssGet(any())).thenAnswer { stored }
            whenever(vssListKeys(anyOrNull())).thenAnswer { listOf(KeyVersion(stored.key, stored.version)) }
            var failNext = true
            whenever(vssPutConditional(any())).thenAnswer { call ->
                val item = call.getArgument<List<ConditionalKeyValue>>(0).single()
                if (item.expectedVersion != stored.version) throw ConditionalWriteException.Conflict()
                stored = VssItem(item.key, item.value, item.expectedVersion + 1)
                if (failNext) {
                    failNext = false
                    throw ConditionalWriteException.OutcomeUnknown()
                }
                listOf(KeyVersion(item.key, stored.version))
            }
            var localTags = "tags:a,b"
            val merged = mutableListOf<String>()

            val first = sut.putMerged("METADATA", seenVersion = 2, merge = { merged += String(it) }) {
                localTags.toByteArray()
            }
            assertTrue(first.exceptionOrNull() is ConditionalWriteException.OutcomeUnknown)
            localTags = "tags:a"
            val second = sut.putMerged("METADATA", seenVersion = 2, merge = { merged += String(it) }) {
                localTags.toByteArray()
            }

            assertTrue(second.isSuccess)
            assertEquals(emptyList(), merged)
        }
    }

    @Test
    fun `getVersion returns the version of the exact key only`() = test {
        setUpClient()
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertTrue(sut.setup().isSuccess)
            whenever(
                vssListKeys(anyOrNull())
            ).thenReturn(listOf(KeyVersion("METADATA_OLD", 9L), KeyVersion("METADATA", 4L)))

            assertEquals(4L, sut.getVersion("METADATA").getOrNull())
            assertEquals(null, sut.getVersion("ACTIVITY").getOrThrow())
        }
    }

    private suspend fun setUpClient() {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(TEST_MNEMONIC)
        whenever(vssStoreIdProvider.getVssStoreId(any())).thenReturn("test-store-id")
    }

    companion object {
        private const val VSS_FFI_CLASS = "com.synonym.vssclient.Vss_rust_client_ffiKt"
        private const val TEST_MNEMONIC = "abandon abandon abandon abandon abandon abandon " +
            "abandon abandon abandon abandon abandon about"
    }
}
