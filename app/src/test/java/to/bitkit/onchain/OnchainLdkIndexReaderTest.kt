package to.bitkit.onchain

import android.content.Context
import com.synonym.bitkitcore.AddressType
import com.synonym.vssclient.LdkOnchainIndexState
import com.synonym.vssclient.LdkOnchainRevealIndex
import com.synonym.vssclient.VssException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import to.bitkit.data.backup.VssBackupClientLdk
import to.bitkit.env.Env
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.InMemoryDataStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The parts of the import that the app supplies: which errors of the VSS client are final, which wallet the reader
 * serves, what counts as files of ldk-node, and how the record keeps the import. None of it reaches a server.
 */
class OnchainLdkIndexReaderTest : BaseUnitTest() {
    private companion object {
        const val MNEMONIC = "not a mnemonic"
        val SEGWIT = OnchainAccount(AddressType.P2WPKH)
        val TAPROOT = OnchainAccount(AddressType.P2TR)
    }

    @get:Rule
    val files = TemporaryFolder()

    private val context = mock<Context>()
    private val client = mock<VssBackupClientLdk>()
    private val sut = OnchainLdkIndexReader(context, client)

    // region the errors of the import

    @Test
    fun `only a timeout and a changed seed of the import's own errors can pass`() {
        assertFalse(OnchainLdkImportError.TimedOut().isFinal)
        assertFalse(OnchainLdkImportError.SeedChanged().isFinal)
        listOf(
            OnchainLdkImportError.EmptyStore(),
            OnchainLdkImportError.UnexpectedAnswer(),
            OnchainLdkImportError.UnsupportedWallet(),
        ).forEach {
            assertTrue(it.isFinal, it::class.simpleName)
        }
    }

    @Test
    fun `a store in which every account is absent is an empty one`() {
        val suffixes = listOf("native_segwit", "taproot")
        assertFailsWith<OnchainLdkImportError.EmptyStore> {
            OnchainLdkIndexImport.bySuffix(suffixes.map(OnchainLdkRevealIndex::absent), suffixes)
        }
        // One account that is there, readable or not, makes it a store of ldk-node
        listOf(OnchainLdkRevealIndex("taproot", null), OnchainLdkRevealIndex.unreadable("taproot")).forEach {
            val answer = listOf(OnchainLdkRevealIndex.absent("native_segwit"), it)
            assertEquals(answer, OnchainLdkIndexImport.bySuffix(answer, suffixes).values.toList())
        }
        assertFailsWith<OnchainLdkImportError.UnexpectedAnswer> {
            OnchainLdkIndexImport.bySuffix(emptyList(), suffixes)
        }
    }

    // endregion

    // region the reader

    @Test
    fun `the reader refuses a wallet index it has no store for`() = test {
        assertFailsWith<OnchainLdkImportError.UnsupportedWallet> {
            sut.read(1, listOf("native_segwit"), MNEMONIC, null)
        }

        // Refused before the client is set up, so nothing is sent
        verifyNoInteractions(client)
    }

    @Test
    fun `the reader passes on what it is asked and answers for each account without the change index`() = test {
        val suffixes = listOf("native_segwit", "taproot", "legacy", "nested_segwit")
        whenever(client.ldkOnchainRevealIndexes(any(), any(), anyOrNull(), any())).thenReturn(
            Result.success(
                listOf(
                    LdkOnchainRevealIndex("native_segwit", LdkOnchainIndexState.Read(30u, 12u, null)),
                    LdkOnchainRevealIndex("taproot", LdkOnchainIndexState.Read(null, 3u, 7u)),
                    LdkOnchainRevealIndex("legacy", LdkOnchainIndexState.Absent),
                    LdkOnchainRevealIndex("nested_segwit", LdkOnchainIndexState.Unreadable("could not decrypt")),
                )
            )
        )

        val answer = sut.read(0, suffixes, MNEMONIC, "passphrase")

        assertEquals(
            listOf(
                OnchainLdkRevealIndex("native_segwit", 30u, null),
                OnchainLdkRevealIndex("taproot", null, 7u),
                OnchainLdkRevealIndex.absent("legacy"),
                OnchainLdkRevealIndex.unreadable("nested_segwit"),
            ),
            answer,
        )
        verify(client).ldkOnchainRevealIndexes(suffixes, MNEMONIC, "passphrase", 0)
    }

    @Test
    fun `no text of the client decides what an account's state is`() = test {
        // The reason of an unreadable account is free text, and a readable one is not judged by any text
        val reasons = listOf("", "the server sent no value", "invalid mnemonic", "is not a stored object")
        whenever(client.ldkOnchainRevealIndexes(any(), any(), anyOrNull(), any())).thenReturn(
            Result.success(reasons.map { LdkOnchainRevealIndex("taproot", LdkOnchainIndexState.Unreadable(it)) })
        )

        val answer = sut.read(0, listOf("taproot"), MNEMONIC, null)

        assertEquals(reasons.map { OnchainLdkRevealIndex.unreadable("taproot") }, answer)
    }

    @Test
    fun `a failure of the whole read is passed on as it is and can pass`() = test {
        listOf(
            VssException.InvalidData("could not decrypt ldk-node's schema version"),
            VssException.InvalidData("the mnemonic is not the one the LDK client was created with"),
            VssException.NetworkException("no route"),
            VssException.AuthException("rejected"),
            IOException("reset"),
        ).forEach { failure ->
            whenever(client.ldkOnchainRevealIndexes(any(), any(), anyOrNull(), any()))
                .thenReturn(Result.failure(failure))

            val thrown = runCatching { sut.read(0, listOf("native_segwit"), MNEMONIC, null) }.exceptionOrNull()

            assertSame(failure, thrown)
            assertFalse(thrown is OnchainLdkImportError)
        }
    }

    // endregion

    // region files of ldk-node

    @Test
    fun `files of ldk-node are anything in its directory`() {
        val directory = File(files.root, "ldk")

        assertFalse(OnchainLdkIndexImport.ldkNodeLeftFiles(directory), "no directory")
        assertTrue(directory.mkdirs())
        assertFalse(OnchainLdkIndexImport.ldkNodeLeftFiles(directory), "an empty directory")
        val file = File(directory, "network_graph_cache")
        assertTrue(file.createNewFile())
        assertTrue(OnchainLdkIndexImport.ldkNodeLeftFiles(directory))
        // What cannot be listed is not a sign that ldk-node never ran
        assertTrue(OnchainLdkIndexImport.ldkNodeLeftFiles(file))
    }

    @Test
    fun `the directory of ldk-node is looked at where the app keeps it and is not created`() {
        whenever(context.filesDir).thenReturn(files.root)
        val wallet0 = File(files.root, "${Env.network.name.lowercase()}/wallet0/ldk")
        val wallet1 = File(files.root, "${Env.network.name.lowercase()}/wallet1/ldk")

        assertFalse(sut.ldkNodeRan(0))
        assertFalse(wallet0.exists(), "asking created the directory")

        // The marker the app writes there itself counts: any file does
        assertTrue(wallet0.mkdirs())
        assertFalse(sut.ldkNodeRan(0))
        assertTrue(File(wallet0, "legacy_routing_data_cleared").createNewFile())
        assertTrue(sut.ldkNodeRan(0))
        assertFalse(sut.ldkNodeRan(1), "the files of another wallet")
        assertFalse(wallet1.exists())
    }

    @Test
    fun `the directory asked about is the one the app gives ldk-node`() {
        whenever(context.filesDir).thenReturn(files.root)
        Env.initAppStoragePath(files.root.absolutePath)

        val used = File(Env.ldkStoragePath(3))
        assertFalse(used.exists(), "asking for the path creates nothing")
        assertFalse(sut.ldkNodeRan(3))
        assertTrue(used.mkdirs())
        assertTrue(File(used, "network_graph_cache").createNewFile())

        assertTrue(sut.ldkNodeRan(3))
        sut.deleteLdkFiles(3)
        assertFalse(used.exists())
        // What is already gone is as good as deleted
        sut.deleteLdkFiles(3)
        assertFalse(used.exists())
    }

    // endregion

    // region the record

    @Test
    fun `only a lost record forgets what was imported`() {
        val imported = OnchainWalletFloors().oweImport().imported(SEGWIT)
        assertFalse(imported.isImportOwed(SEGWIT))
        assertTrue(imported.isImportOwed(TAPROOT))
        assertFalse(imported.withLostStore().isImportOwed(SEGWIT), "the floors still hold what was imported")
        assertFalse(imported.requireGap(1_000u).isImportOwed(SEGWIT))
        assertFalse(imported.oweImport().isImportOwed(SEGWIT))
        assertTrue(lostOnchainWalletFloors().isImportOwed(SEGWIT))
        assertEquals(emptySet(), lostOnchainWalletFloors().imported)
        // A wallet that is new owes none, whatever is in `imported`
        assertFalse(OnchainWalletFloors().isImportOwed(SEGWIT))
        assertFalse(OnchainWalletFloors(requiredGap = 1_000u).isImportOwed(SEGWIT))
        assertFalse(OnchainWalletFloors(imported = setOf("x")).isImportOwed(SEGWIT))
    }

    @Test
    fun `the import state is stored and a record from before it owes it with a gap`() = test {
        val stored = OnchainWalletFloors(requiredGap = 20u, walletTag = "tag").oweImport().imported(SEGWIT)
        val written = ByteArrayOutputStream()
        OnchainRevealFloorSerializer.writeTo(OnchainRevealFloorData(wallets = mapOf("0" to stored)), written)
        assertEquals(stored, read(written.toString()).load(0))

        // Written by the version before the import existed
        val used = """{"wallets":{"0":{"floors":{"nativeSegwit:0":4},"requiredGap":20,"scanned":[],"walletTag":"t"}}}"""
        assertTrue(read(used).load(0)!!.importOwed, "a seed that was used before")
        assertEquals(emptySet(), read(used).load(0)!!.imported)
        assertTrue(read(used).load(0)!!.isImportOwed(SEGWIT))

        val new = """{"wallets":{"0":{"floors":{"nativeSegwit:0":4},"scanned":[],"walletTag":"t"}}}"""
        assertFalse(read(new).load(0)!!.importOwed)

        // A record that has the field keeps what it says
        val done = """{"wallets":{"0":{"requiredGap":20,"importOwed":false}}}"""
        assertFalse(read(done).load(0)!!.importOwed)
    }

    @Test
    fun `a record that cannot be read owes the import`() = test {
        val content = """{"wallets":{"0":{"floors":{"nativeSegwit:0":-1},"importOwed":false}}}"""

        assertTrue(read(content).load(0)!!.isImportOwed(SEGWIT))
    }

    private suspend fun read(content: String): OnchainRevealFloorStore = OnchainRevealFloorStore(
        InMemoryDataStore(OnchainRevealFloorSerializer.readFrom(ByteArrayInputStream(content.encodeToByteArray())))
    )

    // endregion
}
