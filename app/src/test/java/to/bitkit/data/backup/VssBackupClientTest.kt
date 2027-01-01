package to.bitkit.data.backup

import com.synonym.vssclient.VssItem
import com.synonym.vssclient.VssMergeException
import com.synonym.vssclient.VssMergeHandler
import com.synonym.vssclient.VssMergeHandlerException
import com.synonym.vssclient.VssMerged
import com.synonym.vssclient.vssDeriveStoreId
import com.synonym.vssclient.vssMergeStored
import com.synonym.vssclient.vssPutMerged
import com.synonym.vssclient.vssStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.serialization.SerializationException
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.keychain.Keychain
import to.bitkit.env.Env
import to.bitkit.repositories.BackupRepo
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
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
            assertSetup()
            assertEquals(listOf(Env.vssStoreIdPrefix, TEST_MNEMONIC, "test-passphrase"), deriveArguments)
            assertEquals(
                listOf(Env.vssServerUrl, "captured-store", TEST_MNEMONIC, "test-passphrase", Env.lnurlAuthServerUrl),
                setupArguments,
            )
        }
    }

    @Test
    fun `a read inside a limit fails once it is over, and never as no backup`() = test {
        // The client is not set up, so the read waits
        val read = async(VssReadLimit(60.seconds)) { sut.getObject("METADATA") }
        advanceTimeBy(59.seconds)
        assertFalse(read.isCompleted)
        advanceTimeBy(2.seconds)

        assertIs<VssReadTimedOut>(read.await().exceptionOrNull())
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
            assertSetup()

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
    fun `delete all deletes the named backups, keeps the Spark exit data and lists nothing`() = test {
        setUpClient()
        val calls = mutableListOf<Pair<String, Any?>>()
        mockStatic(Class.forName(VSS_FFI_CLASS)) { invocation ->
            when (val name = invocation.method.name) {
                "vssDeriveStoreId" -> "captured-store"
                "vssDelete", "vssListKeys", "vssLdkDelete" -> {
                    calls += name to invocation.arguments.first()
                    if (name == "vssListKeys") emptyList<Any>() else invocation.arguments.first() != "BLOCKTANK"
                }
                else -> null
            }
        }.use {
            assertSetup()

            assertEquals(5, sut.deleteAllKeys().getOrNull())
        }
        val names = listOf(
            "ACTIVITY",
            "WALLET",
            "SETTINGS",
            "WIDGETS",
            "METADATA",
            "BLOCKTANK",
        )
        assertEquals(names.map { Pair<String, Any?>("vssDelete", it) }, calls)
    }

    @Test
    fun `a single delete takes only a named backup`() = test {
        setUpClient()
        val deleted = mutableListOf<Any?>()
        mockStatic(Class.forName(VSS_FFI_CLASS)) { invocation ->
            when (invocation.method.name) {
                "vssDeriveStoreId" -> "captured-store"
                "vssDelete" -> deleted.add(invocation.arguments.first())
                else -> null
            }
        }.use {
            assertSetup()
            val spared = listOf(
                "manager",
                "monitors",
                "LIGHTNING_CONNECTIONS",
                "wallet",
                "USDT_RECOVERY",
                "USDT_RECOVERY_V1_a",
                "SPARK_EXIT",
                BackupRepo.rejectedExitKey(byteArrayOf(1)),
                "",
            )
            spared.forEach { assertIs<VssKeyNotDeletable>(sut.deleteObject(it).exceptionOrNull(), it) }
            assertEquals(emptyList(), deleted)

            assertEquals(true, sut.deleteObject("WALLET").getOrNull())
            assertEquals(listOf<Any?>("WALLET"), deleted)
        }
    }

    @Test
    fun `putMerged reports a copy merge cannot decode as undecodable`() = test {
        setUpClient()
        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertSetup()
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
            assertSetup()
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
            assertSetup()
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
            assertSetup()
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
            assertSetup()
            whenever(vssMergeStored(any(), any(), anyOrNull(), any())).thenAnswer { call ->
                val handler = call.getArgument<VssMergeHandler>(3)
                val failure = assertFailsWith<VssMergeHandlerException.Undecodable> {
                    handler.merge("old".toByteArray())
                }
                throw VssMergeException.Handler(failure.toString())
            }

            val result = sut.mergeStored("ACTIVITY", seen = MergedCopy(1)) { throw error }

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
            assertSetup()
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
            assertSetup()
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
