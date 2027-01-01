package to.bitkit.onchain

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import com.synonym.bitkitcore.AddressType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import org.junit.Test
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.InMemoryDataStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OnchainRevealFloorStoreTest : BaseUnitTest() {
    private companion object {
        val SEGWIT = OnchainAccount(AddressType.P2WPKH)
        val TAPROOT = OnchainAccount(AddressType.P2TR)
        val SERVER_ACCOUNT = OnchainAccount(AddressType.P2WPKH, 1u)
    }

    private val sut = OnchainRevealFloorStore(InMemoryDataStore(OnchainRevealFloorData()))

    @Test
    fun `a wallet the app never opened has no record`() = test {
        assertNull(sut.load(0))
    }

    @Test
    fun `a floor goes up and never down`() = test {
        val floors = OnchainWalletFloors().raise(SEGWIT, 0u)
        assertEquals(0u, floors.floorOf(SEGWIT))

        val raised = floors.raise(SEGWIT, 7u).raise(SEGWIT, 3u).raise(SEGWIT, 7u)

        assertEquals(7u, raised.floorOf(SEGWIT))
        assertNull(raised.floorOf(TAPROOT))
    }

    @Test
    fun `floors are kept per wallet, address type and account index`() = test {
        sut.update(0) { OnchainWalletFloors().raise(SEGWIT, 7u).raise(TAPROOT, 2u).raise(SERVER_ACCOUNT, 5u) }
        sut.update(1) { OnchainWalletFloors().raise(SEGWIT, 40u) }

        val first = sut.load(0)
        val second = sut.load(1)

        assertEquals(listOf(7u, 2u, 5u), listOf(SEGWIT, TAPROOT, SERVER_ACCOUNT).map { first?.floorOf(it) })
        assertEquals(40u, second?.floorOf(SEGWIT))
        assertNull(second?.floorOf(TAPROOT))
    }

    @Test
    fun `an account of an unsupported address type gets no floor`() = test {
        assertFailsWith<IllegalArgumentException> {
            sut.update(0) { OnchainWalletFloors().raise(OnchainAccount(AddressType.P2WSH), 1u) }
        }

        assertNull(sut.load(0))
    }

    @Test
    fun `an update returns the new record and null removes it without touching other wallets`() = test {
        sut.update(1) { OnchainWalletFloors(isStoreCreated = true) }

        val written = sut.update(0) { (it ?: OnchainWalletFloors()).raise(SEGWIT, 7u) }
        val removed = sut.update(0) { null }

        assertEquals(7u, written?.floorOf(SEGWIT))
        assertNull(removed)
        assertNull(sut.load(0))
        assertEquals(OnchainWalletFloors(isStoreCreated = true), sut.load(1))
    }

    @Test
    fun `a required gap never shrinks and an account owes a scan until one that wide covered it`() = test {
        val required = OnchainWalletFloors().requireGap(50u).requireGap(20u)
        assertEquals(50u, required.requiredGap)
        assertEquals(1_000u, required.requireGap(1_000u).requiredGap)

        assertTrue(required.isScanOwed(SEGWIT))
        assertTrue(required.scanned(49u, listOf(SEGWIT)).isScanOwed(SEGWIT))
        val scanned = required.scanned(50u, listOf(SEGWIT))
        assertFalse(scanned.isScanOwed(SEGWIT))
        assertTrue(scanned.isScanOwed(TAPROOT))
        assertTrue(scanned.isScanOwed(SERVER_ACCOUNT))
        assertEquals(50u, scanned.requiredGap)

        assertTrue(scanned.unscanned(SEGWIT).isScanOwed(SEGWIT))
        val lost = scanned.withLostStore()
        assertTrue(lost.isScanOwed(SEGWIT))
        assertEquals(1_000u, lost.requiredGap)
        assertTrue(lost.isStoreCreated)
        assertEquals(
            OnchainWalletFloors(isStoreCreated = true, requiredGap = 1_000u, importOwed = true),
            lostOnchainWalletFloors(),
        )
        assertTrue(scanned.requireGap(1_000u).scanned(50u, listOf(TAPROOT)).isScanOwed(TAPROOT))
        assertTrue(scanned.requireGap(1_000u).isScanOwed(SEGWIT))
        assertFalse(scanned.requireGap(50u).isScanOwed(SEGWIT))
    }

    @Test
    fun `a wallet that requires no gap owes no scan`() = test {
        val floors = OnchainWalletFloors().raise(SEGWIT, 3u)

        assertFalse(floors.isScanOwed(SEGWIT))
        assertFalse(floors.isScanOwed(TAPROOT))
        assertEquals(floors, floors.scanned(20u, listOf(SEGWIT)))
    }

    @Test
    fun `a raise to a known index owes a sync and keeps every other fact`() = test {
        val floors = OnchainWalletFloors(nodeIndexCurrent = true, completeOnce = true)
            .requireGap(1_000u)
            .indexed(TAPROOT)
            .scanned(1_000u, listOf(SEGWIT))

        val raised = floors.reserved(SEGWIT, 5u).reserved(TAPROOT, 6u)

        assertEquals(floors.raise(SEGWIT, 5u).raise(TAPROOT, 6u), raised.copy(syncOwed = emptySet()))
        assertFalse(raised.mayHandOut(SEGWIT))
        assertFalse(raised.mayHandOut(TAPROOT))
        val synced = raised.synced(listOf(SEGWIT))
        assertTrue(synced.mayHandOut(SEGWIT))
        assertFalse(synced.mayHandOut(TAPROOT))
        // Nothing at or below the floor, and a lost store takes back no owed sync
        assertEquals(synced, synced.reserved(SEGWIT, 5u))
        assertTrue(synced.withLostStore().isSyncOwed(TAPROOT))
    }

    @Test
    fun `an account hands out an address after its scan, or from the last index of ldk-node`() = test {
        val owing = OnchainWalletFloors(nodeIndexCurrent = true).requireGap(1_000u)

        assertFalse(owing.mayHandOut(SEGWIT))
        assertTrue(owing.scanned(1_000u, listOf(SEGWIT)).mayHandOut(SEGWIT))
        assertTrue(owing.indexed(SEGWIT).mayHandOut(SEGWIT))
        assertFalse(owing.indexed(SEGWIT).mayHandOut(TAPROOT))
        assertFalse(owing.copy(nodeIndexCurrent = false).indexed(SEGWIT).mayHandOut(SEGWIT))
        assertTrue(OnchainWalletFloors().mayHandOut(SEGWIT))
    }

    @Test
    fun `a lost store takes back everything the record knew about the wallet's view`() = test {
        val known = OnchainWalletFloors(nodeIndexCurrent = true, syncedOnce = true, completeOnce = true).indexed(SEGWIT)

        val lost = known.withLostStore()

        assertEquals(OnchainWalletFloors().withLostStore(), lost)
        assertFalse(lost.syncedOnce || lost.completeOnce || lost.nodeIndexCurrent || lost.mayHandOut(SEGWIT))
        val restored = OnchainWalletFloors(restored = true, completeOnce = true, requiredGap = 1_000u)
            .indexed(SEGWIT)
            .handedOut(SEGWIT, 3u)
            .reached(100u)
        assertEquals(OnchainWalletFloors().withLostStore(), restored.withLostStore())
    }

    @Test
    fun `an account of a restored wallet hands out 20 addresses before its scan once the view is complete`() = test {
        val waiting = OnchainWalletFloors(restored = true, requiredGap = 1_000u).indexed(SEGWIT)
        assertFalse(waiting.mayHandOut(SEGWIT))
        val known = waiting.copy(completeOnce = true)
        assertTrue(known.mayHandOut(SEGWIT, 20u))
        assertFalse(known.mayHandOut(SEGWIT, 21u))
        assertFalse(known.mayHandOut(TAPROOT))
        assertFalse(known.indexed(SERVER_ACCOUNT).mayHandOut(SERVER_ACCOUNT))
        assertFalse(known.reserved(SEGWIT, 5u).mayHandOut(SEGWIT))
        assertTrue(known.handedOut(SEGWIT, 19u).mayHandOut(SEGWIT))
        val usedUp = known.handedOut(SEGWIT, 20u)
        assertFalse(usedUp.mayHandOut(SEGWIT))
        assertTrue(usedUp.scanned(1_000u, listOf(SEGWIT)).mayHandOut(SEGWIT, 100u))
        assertTrue(known.isEarly(SEGWIT))
        assertFalse(known.isEarly(TAPROOT))
        assertFalse(known.scanned(1_000u, listOf(SEGWIT)).isEarly(SEGWIT))
        // No limit where ldk-node's index is the last one, and nothing is counted behind the scan
        val updated = OnchainWalletFloors(nodeIndexCurrent = true, requiredGap = 1_000u).indexed(SEGWIT)
        assertTrue(updated.handedOut(SEGWIT, 30u).mayHandOut(SEGWIT, 30u))
        assertFalse(updated.isEarly(SEGWIT))
        assertEquals(OnchainWalletFloors(), OnchainWalletFloors().handedOut(SEGWIT, 1u))
    }

    @Test
    fun `the file keeps what was written`() = test {
        val written = OnchainRevealFloorData(
            mapOf(
                "0" to OnchainWalletFloors(isStoreCreated = true)
                    .raise(SEGWIT, 7u)
                    .requireGap(1_000u)
                    .scanned(1_000u, listOf(SEGWIT, SERVER_ACCOUNT))
                    .copy(requestedGap = 200u, nodeIndexCurrent = true, syncedOnce = true, completeOnce = true)
                    .copy(restored = true, earlyAddresses = mapOf(SEGWIT.floorKey() to 4u))
                    .indexed(SEGWIT),
                "3" to OnchainWalletFloors().raise(SERVER_ACCOUNT, 4_000_000_000u),
            )
        )
        val bytes = ByteArrayOutputStream().also { OnchainRevealFloorSerializer.writeTo(written, it) }.toByteArray()

        val read = OnchainRevealFloorSerializer.readFrom(ByteArrayInputStream(bytes))

        assertEquals(written, read)
    }

    @Test
    fun `a record that says the node started counts as restored`() = test {
        val file = """{"wallets":{"0":{"isStoreCreated":true,"requiredGap":1000,"importOwed":true,""" +
            """"restored":true,"nodeStarted":true}}}"""

        val read = OnchainRevealFloorSerializer.readFrom(ByteArrayInputStream(file.toByteArray()))

        val record = checkNotNull(read.recordOf("0"))
        assertEquals(
            OnchainWalletFloors(isStoreCreated = true, requiredGap = 1_000u, importOwed = true, restored = true),
            record,
        )
        assertTrue(record.indexed(SEGWIT).isEarly(SEGWIT))
    }

    @Test
    fun `the mark of unread scan events is in a record only while it is set`() = test {
        suspend fun bytesOf(floors: OnchainWalletFloors) = ByteArrayOutputStream()
            .also { OnchainRevealFloorSerializer.writeTo(OnchainRevealFloorData(mapOf("0" to floors)), it) }
            .toByteArray()
        val marked = OnchainWalletFloors(scanEventsUnread = true)

        assertFalse("scanEventsUnread" in bytesOf(OnchainWalletFloors()).decodeToString())
        val read = OnchainRevealFloorSerializer.readFrom(ByteArrayInputStream(bytesOf(marked)))
        assertEquals(marked, read.wallets["0"])
        assertFalse(marked.withLostStore().scanEventsUnread)
    }

    @Test
    fun `a file whose content cannot be read is reported as corrupt and not read as empty`() = test {
        listOf("", "{", "[]", "null").forEach { content ->
            assertFailsWith<CorruptionException>(content) {
                OnchainRevealFloorSerializer.readFrom(ByteArrayInputStream(content.encodeToByteArray()))
            }
        }
    }

    @Test
    fun `a record that cannot be read is a lost one and leaves the other wallets their records`() = test {
        val content = """{"wallets":{"0":{"floors":{"nativeSegwit:0":-1}},"1":{"floors":{"nativeSegwit:0":4}}}}"""

        val read = OnchainRevealFloorSerializer.readFrom(ByteArrayInputStream(content.encodeToByteArray()))

        assertEquals(lostOnchainWalletFloors(), read.wallets["0"])
        assertEquals(OnchainWalletFloors().raise(SEGWIT, 4u), read.wallets["1"])
        assertFalse(read.wasUnreadable)
    }

    @Test
    fun `in a file that was unreadable every wallet without a record lost one, until it is written or wiped`() =
        test {
            val unreadable = OnchainRevealFloorStore(InMemoryDataStore(OnchainRevealFloorData(wasUnreadable = true)))

            assertEquals(lostOnchainWalletFloors(), unreadable.load(0))
            assertEquals(lostOnchainWalletFloors(), unreadable.load(7))
            assertEquals(lostOnchainWalletFloors().raise(SEGWIT, 3u), unreadable.update(0) { it?.raise(SEGWIT, 3u) })

            assertNull(unreadable.update(7) { null })
            assertEquals(OnchainWalletFloors(), unreadable.load(7))
            assertEquals(lostOnchainWalletFloors().raise(SEGWIT, 3u), unreadable.load(0))
            assertEquals(lostOnchainWalletFloors(), unreadable.load(1))
        }

    // A read that fails says nothing about what the file holds. Reported as corrupt, the file would be replaced and
    // the floors of every wallet would be gone after one failed read.
    @Test
    fun `a read that fails is thrown and not reported as a corrupt file`() = test {
        val error = runCatching {
            OnchainRevealFloorSerializer.readFrom(
                object : InputStream() {
                    override fun read(): Int = throw IOException("EIO")
                }
            )
        }.exceptionOrNull()

        assertTrue(error is IOException)
        assertFalse(error is CorruptionException, "DataStore replaces the file for a CorruptionException")
    }

    @Test
    fun `the look for unlisted activities is owed once by a store of a seed that was used before`() {
        val used = OnchainWalletFloors().requireGap(20u)
        val hidden = used.copy(unlistedHidden = true)

        assertFalse(OnchainWalletFloors().isUnlistedOwed())
        assertFalse(OnchainWalletFloors(unlistedHidden = true).isUnlistedOwed())
        assertTrue(used.isUnlistedOwed())
        assertFalse(hidden.isUnlistedOwed())
        assertFalse(hidden.requireGap(1_000u).isUnlistedOwed())
        assertTrue(hidden.withLostStore().isUnlistedOwed())
        assertTrue(lostOnchainWalletFloors().isUnlistedOwed())
    }

    @Test
    fun `a required or requested gap outside what the wallet takes is brought into range when read`() = test {
        val content = """{"wallets":{"0":{"requiredGap":5000,"requestedGap":0},"1":{"requiredGap":200}}}"""
        val read = OnchainRevealFloorSerializer.readFrom(ByteArrayInputStream(content.encodeToByteArray()))
        val store = OnchainRevealFloorStore(InMemoryDataStore(read))

        // Records from before the import existed: with a gap they owe it
        assertEquals(OnchainWalletFloors(requiredGap = 1_000u, requestedGap = 1u, importOwed = true), store.load(0))
        assertEquals(OnchainWalletFloors(requiredGap = 200u, importOwed = true), store.load(1))
    }

    @Test
    fun `the scan of a restore is owed until every loaded account is covered, and never after the look`() {
        val loaded = listOf(SEGWIT, TAPROOT)
        val restored = OnchainWalletFloors(restored = true).requireGap(1_000u)
        val scanned = restored.scanned(1_000u, loaded)
        val looked = scanned.copy(unlistedHidden = true)

        assertTrue(restored.isRestoreScanOwed(loaded))
        assertTrue(restored.reached(100u).isRestoreScanOwed(loaded), "after the first sync")
        assertTrue(restored.scanned(20u, loaded).isRestoreScanOwed(loaded), "after a scan that is too narrow")
        assertTrue(restored.scanned(1_000u, listOf(SEGWIT)).isRestoreScanOwed(loaded), "one of two")
        assertFalse(scanned.isRestoreScanOwed(loaded))
        assertFalse(scanned.isRestoreScanOwed(loaded + SERVER_ACCOUNT), "a watch-only account")
        assertTrue(looked.unscanned(SEGWIT).isScanOwed(SEGWIT))
        assertFalse(looked.unscanned(SEGWIT).isRestoreScanOwed(loaded), "a later scan")
        assertFalse(looked.isRestoreScanOwed(loaded + SERVER_ACCOUNT), "an account added after the look")
        assertFalse(restored.copy(restored = false).isRestoreScanOwed(loaded), "not restored")
        assertFalse(OnchainWalletFloors(restored = true).isRestoreScanOwed(loaded), "owes no scan")
        assertFalse(restored.withLostStore().isRestoreScanOwed(loaded), "lost store")
    }

    @Test
    fun `a record of a restored wallet from before its tip was kept can be read`() = test {
        val stored = """{"wallets":{"0":{"restored":true,"syncedOnce":true},"1":{"syncedOnce":true}}}"""

        val wallets = OnchainRevealFloorSerializer.readFrom(stored.byteInputStream()).wallets

        assertEquals(UInt.MAX_VALUE, wallets["0"]?.historyUpTo())
        assertEquals(100u, wallets["0"]?.reached(100u)?.reached(105u)?.historyUpTo())
        assertEquals(wallets["1"], wallets["1"]?.reached(100u))
        assertNull(wallets["1"]?.historyUpTo())
    }

    @Test
    fun `a read after one that failed reads the file again`() = test {
        val file = File.createTempFile("floors", ".json")
        file.writeText("""{"wallets":{"0":{"floors":{"nativeSegwit:0":7}}}}""")
        var reads = 0
        val failingOnce = object : Serializer<OnchainRevealFloorData> by OnchainRevealFloorSerializer {
            override suspend fun readFrom(input: InputStream): OnchainRevealFloorData {
                if (++reads == 1) throw IOException("EIO")
                return OnchainRevealFloorSerializer.readFrom(input)
            }
        }
        val job = Job()
        try {
            val store = OnchainRevealFloorStore(
                DataStoreFactory.create(
                    serializer = failingOnce,
                    scope = CoroutineScope(testDispatcher + job),
                    produceFile = { file },
                )
            )

            assertFailsWith<IOException> { store.load(0) }

            assertEquals(7u, store.load(0)?.floorOf(SEGWIT))
            assertEquals(2, reads)
            store.update(1) { OnchainWalletFloors().raise(SEGWIT, 3u) }
            assertEquals(7u, OnchainRevealFloorSerializer.readFrom(file.inputStream()).wallets["0"]?.floorOf(SEGWIT))
        } finally {
            job.cancel()
            file.delete()
        }
    }

    // DataStore answers a read from memory and starts a write from the file. So a file that is deleted during a
    // session is noticed at the next write, which finds no record. The service treats that as a lost record.
    @Test
    fun `a file deleted during a session is read from memory and found empty by the next write`() = test {
        val file = File.createTempFile("floors", ".json").also { it.delete() }
        val job = Job()
        try {
            val store = OnchainRevealFloorStore(
                DataStoreFactory.create(
                    serializer = OnchainRevealFloorSerializer,
                    scope = CoroutineScope(testDispatcher + job),
                    produceFile = { file },
                )
            )
            store.update(0) { OnchainWalletFloors(isStoreCreated = true).raise(SEGWIT, 7u) }
            store.update(1) { OnchainWalletFloors().raise(SEGWIT, 3u) }
            assertTrue(file.delete())

            assertEquals(7u, store.load(0)?.floorOf(SEGWIT))
            var found: OnchainWalletFloors? = OnchainWalletFloors()
            store.update(1) {
                found = it
                OnchainWalletFloors().raise(SEGWIT, 4u)
            }

            assertNull(found)
            assertNull(store.load(0))
            assertEquals(4u, store.load(1)?.floorOf(SEGWIT))
        } finally {
            job.cancel()
            file.delete()
        }
    }
}
