package to.bitkit.data.backup

import com.synonym.vssclient.ConditionalKeyValue
import com.synonym.vssclient.ConditionalWriteException
import com.synonym.vssclient.KeyVersion
import com.synonym.vssclient.VssException
import com.synonym.vssclient.VssItem
import com.synonym.vssclient.vssDeriveStoreId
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
import org.mockito.kotlin.whenever
import to.bitkit.data.keychain.Keychain
import to.bitkit.env.Env
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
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
    fun `putMerged merges a copy another device stores meanwhile before writing over it`() = test {
        setUpClient()
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertSetup()
            var stored = VssItem("ACTIVITY", "b1".toByteArray(), 1L)
            whenever(vssGet(any())).thenAnswer { stored }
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
    fun `putMerged does not merge the copy this device last wrote`() = test {
        setUpClient()
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertSetup()
            whenever(vssGet(any())).thenReturn(VssItem("METADATA", "own".toByteArray(), 5L))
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
            assertSetup()
            whenever(vssGet(any())).thenReturn(VssItem("ACTIVITY", "other".toByteArray(), 1L))
            whenever(vssPutConditional(any())).thenThrow(ConditionalWriteException.Conflict())

            val result = sut.putMerged("ACTIVITY", seenVersion = 1, merge = {}) { "own".toByteArray() }

            assertTrue(result.exceptionOrNull() is VssMergeConflict)
        }
    }

    @Test
    fun `putMerged merges a copy at version one even when this device last saw it`() = test {
        setUpClient()
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertSetup()
            whenever(vssGet(any())).thenReturn(VssItem("METADATA", "legacy".toByteArray(), 1L))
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
            assertSetup()
            whenever(vssGet(any())).thenReturn(VssItem("ACTIVITY", "newer".toByteArray(), 4L))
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
            assertSetup()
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
    fun `putMerged merges a copy another device wrote after a failed read instead of replacing it`() = test {
        setUpClient()
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertSetup()
            whenever(vssGet(any()))
                .thenThrow(VssException.GetException("undecryptable"))
                .thenReturn(VssItem("ACTIVITY", "from-b".toByteArray(), 8L))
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
            assertSetup()
            var stored = VssItem("METADATA", "tags:a,b".toByteArray(), 2L)
            whenever(vssGet(any())).thenAnswer { stored }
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
