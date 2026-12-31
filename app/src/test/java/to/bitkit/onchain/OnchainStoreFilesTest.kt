package to.bitkit.onchain

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.mock
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OnchainStoreFilesTest {
    companion object {
        private const val STORE = "onchain_wallet.sqlite"
        private const val MOVED = "onchain_wallet.other.sqlite"
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val sut = OnchainWalletCore(mock())
    private val path get() = folder.root.path

    private fun write(name: String, text: String) = File(folder.root, name).writeText(text)

    /** The files of the directory with what is in them. */
    private fun files() = folder.root.listFiles().orEmpty().associate { it.name to it.readText() }

    @Test
    fun `a moved store takes its journal along and leaves the rest of the directory`() {
        write(STORE, "store")
        write("$STORE-journal", "journal")
        write("other-file", "kept")

        sut.moveStoreAside(path)

        assertEquals(mapOf(MOVED to "store", "$MOVED-journal" to "journal", "other-file" to "kept"), files())
        assertFalse(sut.storeExists(path))
    }

    @Test
    fun `a moved store replaces the one moved before with its journal`() {
        write(MOVED, "older")
        write("$MOVED-journal", "older journal")
        write(STORE, "store")

        sut.moveStoreAside(path)

        // The older journal beside the newer store would be taken for its own
        assertEquals(mapOf(MOVED to "store"), files())
    }

    @Test
    fun `a move that died after the journal is finished by the next one`() {
        write(STORE, "store")
        write("$MOVED-journal", "journal")

        sut.moveStoreAside(path)

        assertEquals(mapOf(MOVED to "store", "$MOVED-journal" to "journal"), files())
    }

    @Test
    fun `a moved journal without its store goes, and one beside its store stays`() {
        write(STORE, "store")
        write("$MOVED-journal", "journal")

        sut.deleteStrayMovedJournal(path)
        assertEquals(mapOf(STORE to "store"), files())

        write(MOVED, "moved")
        write("$MOVED-journal", "journal")
        sut.deleteStrayMovedJournal(path)
        assertEquals(mapOf(STORE to "store", MOVED to "moved", "$MOVED-journal" to "journal"), files())
    }

    @Test
    fun `without a store a move does nothing, so a finished one can be repeated`() {
        sut.moveStoreAside(path)
        assertTrue(files().isEmpty())

        write(MOVED, "store")
        write("$MOVED-journal", "journal")
        sut.moveStoreAside(path)
        assertEquals(mapOf(MOVED to "store", "$MOVED-journal" to "journal"), files())
    }

    @Test
    fun `the store that was moved is deleted with its journal and the wallet's own stays`() {
        write(STORE, "store")
        write(MOVED, "moved")
        write("$MOVED-journal", "journal")

        sut.deleteMovedStore(path)
        sut.deleteMovedStore(path)

        assertEquals(mapOf(STORE to "store"), files())
    }
}
