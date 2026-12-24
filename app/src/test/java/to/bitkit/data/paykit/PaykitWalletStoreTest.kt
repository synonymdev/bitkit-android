package to.bitkit.data.paykit

import android.database.sqlite.SQLiteDatabase
import com.synonym.paykit.StorageException
import com.synonym.paykit.StoreWrite
import kotlinx.serialization.builtins.serializer
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.ext.toHex
import to.bitkit.services.paykit.PaykitJsonFile
import java.io.File
import java.security.ProviderException
import javax.crypto.AEADBadTagException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PaykitWalletStoreTest {
    companion object {
        private const val NAMESPACE = "paykit-test"
    }

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val owner = byteArrayOf(1)
    private val otherOwner = byteArrayOf(2)

    @Test
    fun `committed writes read back in key order`() {
        val sut = newStore()
        assertTrue(sut.acquire(NAMESPACE, owner))

        assertTrue(
            sut.commitIf(
                NAMESPACE,
                owner,
                listOf(put("b/2", "two"), put("a/1", "one"), put("b/1", "one-b"), put("b/3", "three")),
            ),
        )

        assertContentEquals("one".encodeToByteArray(), sut.get(NAMESPACE, key("a/1")))
        assertNull(sut.get(NAMESPACE, key("a/2")))
        assertNull(sut.get("other", key("a/1")))
        val scanned = sut.scan(NAMESPACE, key("b/"), after = key("b/1"), limit = 1u)
        assertEquals(listOf("b/2"), scanned.map { it.key.decodeToString() })
        val all = sut.scan(NAMESPACE, key("b/"), null, 10u)
        assertEquals(listOf("b/1", "b/2", "b/3"), all.map { it.key.decodeToString() })
    }

    @Test
    fun `a scan without a start key includes the empty key`() {
        val sut = newStore()
        sut.acquire(NAMESPACE, owner)
        sut.commitIf(NAMESPACE, owner, listOf(StoreWrite.Put(ByteArray(0), "root".encodeToByteArray()), put("a", "1")))

        val all = sut.scan(NAMESPACE, ByteArray(0), null, 10u)
        assertEquals(listOf("", "a"), all.map { it.key.decodeToString() })
        assertEquals(listOf("a"), sut.scan(NAMESPACE, ByteArray(0), ByteArray(0), 10u).map { it.key.decodeToString() })
    }

    @Test
    fun `deletes remove one key or a prefix`() {
        val sut = newStore()
        sut.acquire(NAMESPACE, owner)
        sut.commitIf(NAMESPACE, owner, listOf(put("a/1", "1"), put("a/2", "2"), put("b/1", "3")))

        sut.commitIf(NAMESPACE, owner, listOf(StoreWrite.Delete(key("b/1")), StoreWrite.DeletePrefix(key("a/"))))

        assertTrue(sut.scan(NAMESPACE, ByteArray(0), null, 10u).isEmpty())
    }

    @Test
    fun `scans and prefix deletes find the keys a filter over all keys finds`() {
        // Every key of up to three of these bytes, the empty one too, as text with one character for each byte.
        val bytes = listOf(0x00, 0x7F, 0x80, 0xFE, 0xFF).map { it.toChar().toString() }
        val short = listOf("") + bytes + bytes.flatMap { first -> bytes.map { first + it } }
        val keys = (short + short.filter { it.length == 2 }.flatMap { key -> bytes.map { key + it } }).sorted()
        val sut = newStore()
        fun putAll(namespace: String) =
            assertTrue(sut.commitIf(namespace, owner, keys.shuffled().map { StoreWrite.Put(it.raw(), it.raw()) }))
        fun scan(prefix: String, after: String? = null, limit: UInt = 1_000u, namespace: String = NAMESPACE) =
            sut.scan(namespace, prefix.raw(), after?.raw(), limit).map { it.key.decodeToRaw() }
        listOf(NAMESPACE, "$NAMESPACE-2").forEach {
            assertTrue(sut.acquire(it, owner))
            putAll(it)
        }

        for (prefix in short + "\u00FF\u00FF\u00FF" + "\u0001") {
            for (after in listOf(null, "\u007F\u00FF\u00FF", "\u0001") + short) {
                val expected = keys.filter { it.startsWith(prefix) && (after == null || it > after) }
                assertEquals(expected, scan(prefix, after), "'${prefix.hex()}' after '${after?.hex()}'")
            }

            val paged = generateSequence(scan(prefix, limit = 2u)) { scan(prefix, after = it.last(), limit = 2u) }
                .takeWhile { it.isNotEmpty() }.flatten().toList()
            assertEquals(keys.filter { it.startsWith(prefix) }, paged, "'${prefix.hex()}' in pages")

            assertTrue(sut.commitIf(NAMESPACE, owner, listOf(StoreWrite.DeletePrefix(prefix.raw()))))
            assertEquals(keys.filterNot { it.startsWith(prefix) }, scan(""), "'${prefix.hex()}' deleted")
            putAll(NAMESPACE)
        }
        assertEquals(keys, scan("", namespace = "$NAMESPACE-2"))
    }

    // A search that reads every key gets slower with each payment.
    @Test
    fun `scans and prefix deletes look their keys up in the primary key`() {
        newStore().get(NAMESPACE, key("a"))
        val database = File(tempFolder.root, "paykit.sqlite").path
        val range = listOf("(namespace=? AND key>? AND key<?)")

        SQLiteDatabase.openDatabase(database, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            // What each step of the search looks up, without how this SQLite words the rest.
            fun lookups(sql: String) = db.rawQuery("EXPLAIN QUERY PLAN $sql", null).use { cursor ->
                generateSequence { if (cursor.moveToNext()) cursor.getString(3) else null }
                    .map { "(${it.substringAfter("(", "")}" }.toList()
            }

            for (after in listOf(null, "b", "b/1")) {
                assertEquals(range, lookups(PaykitWalletStore.scanSql(key("b/"), after?.let(::key))), "after '$after'")
            }
            assertEquals(range, lookups(PaykitWalletStore.deletePrefixSql(key("b/"))))
        }
    }

    @Test
    fun `one writer per namespace across handles until it releases`() {
        val sut = newStore()
        val other = newStore()
        assertTrue(sut.acquire(NAMESPACE, owner))

        assertFalse(other.acquire(NAMESPACE, otherOwner))
        assertFalse(sut.acquire(NAMESPACE, otherOwner))
        assertFalse(sut.commitIf(NAMESPACE, otherOwner, listOf(put("a", "x"))))
        assertNull(sut.get(NAMESPACE, key("a")))

        sut.release(NAMESPACE, otherOwner)
        assertFalse(other.acquire(NAMESPACE, otherOwner))
        sut.release(NAMESPACE, owner)
        assertTrue(other.acquire(NAMESPACE, otherOwner))
    }

    @Test
    fun `a value that does not open with this device's key reads as corrupt`() {
        val directory = tempFolder.newFolder()
        val sut = newStore(directory)
        sut.acquire(NAMESPACE, owner)
        sut.commitIf(NAMESPACE, owner, listOf(put("a", "x")))

        val elsewhere = PaykitWalletStore(directory, FakeCipher(mask = 0x5A))

        assertFailsWith<StorageException.Corrupt> { elsewhere.get(NAMESPACE, key("a")) }
    }

    @Test
    fun `a value moved to another namespace reads as corrupt`() {
        val directory = tempFolder.newFolder()
        val sut = newStore(directory)
        sut.acquire(NAMESPACE, owner)
        sut.commitIf(NAMESPACE, owner, listOf(put("a", "x")))
        SQLiteDatabase.openDatabase(File(directory, "paykit.sqlite").path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("UPDATE entries SET namespace = 'other'")
        }

        assertFailsWith<StorageException.Corrupt> { newStore(directory).get("other", key("a")) }
    }

    @Test
    fun `a Keystore that fails to open a value reads as unavailable, not corrupt`() {
        val cipher = FakeCipher()
        val sut = PaykitWalletStore(tempFolder.newFolder(), cipher)
        sut.acquire(NAMESPACE, owner)
        sut.commitIf(NAMESPACE, owner, listOf(put("a", "x")))
        cipher.openError = ProviderException("keystore busy")

        assertFailsWith<StorageException.Unavailable> { sut.get(NAMESPACE, key("a")) }
    }

    @Test
    fun `a namespace too long for a file name still gets one writer`() {
        val sut = newStore()

        assertTrue(sut.acquire("n".repeat(300), owner))
    }

    @Test
    fun `delete removes the store and its key`() {
        val cipher = FakeCipher()
        val sut = PaykitWalletStore(tempFolder.newFolder(), cipher)
        sut.acquire(NAMESPACE, owner)
        sut.commitIf(NAMESPACE, owner, listOf(put("a", "x")))
        assertTrue(sut.exists)

        sut.delete()

        assertFalse(sut.exists)
        assertTrue(cipher.forgotten)
        assertNull(sut.get(NAMESPACE, key("a")))
    }

    @Test
    fun `a store set aside stays readable until the wipe, and the next one starts empty`() {
        val directory = tempFolder.newFolder()
        val aside = File("${directory.path}-removed/app")
        val cipher = FakeCipher()
        val sut = PaykitWalletStore(directory, cipher)
        sut.setAside("app")
        assertFalse(aside.exists())
        sut.acquire(NAMESPACE, owner)
        sut.commitIf(NAMESPACE, owner, listOf(put("a", "x")))
        sut.file("sends.json").writeText("sends")

        sut.setAside("app")

        assertFalse(sut.exists)
        assertFalse(sut.file("sends.json").exists())
        assertNull(sut.get(NAMESPACE, key("a")))
        assertTrue(sut.acquire(NAMESPACE, otherOwner))
        sut.commitIf(NAMESPACE, otherOwner, listOf(put("a", "y")))
        // Named again, as after a crash, it doesn't take the place of the first.
        sut.setAside("app")
        sut.delete()
        assertFalse(cipher.forgotten)
        assertEquals("x", PaykitWalletStore(aside, cipher).get(NAMESPACE, key("a"))?.decodeToString())
        assertEquals("sends", File(aside, "sends.json").readText())

        sut.wipe()

        assertFalse(aside.exists())
        assertFalse(directory.exists())
        assertTrue(cipher.forgotten)
    }

    @Test
    fun `a delete or a wipe that leaves the store fails, and its key is gone all the same`() {
        for (remove in listOf<(PaykitWalletStore) -> Unit>({ it.delete() }, { it.wipe() })) {
            val cipher = FakeCipher()
            // A directory that isn't empty can't be deleted.
            val directory = object : File(tempFolder.newFolder().path) {
                override fun listFiles(): Array<File>? = null
            }
            val sut = PaykitWalletStore(directory, cipher)
            sut.acquire(NAMESPACE, owner)
            sut.commitIf(NAMESPACE, owner, listOf(put("a", "x")))

            assertFailsWith<IllegalStateException> { remove(sut) }

            assertTrue(sut.exists)
            assertTrue(cipher.forgotten)
        }
    }

    @Test
    fun `files a delete left without the database still count`() {
        val directory = tempFolder.newFolder()
        val sut = newStore(directory)
        sut.file("sends.json").writeText("left")
        assertFalse(sut.exists)
        assertTrue(sut.hasFiles)

        sut.delete()

        assertFalse(sut.hasFiles)
    }

    @Test
    fun `a file next to a deleted store is not written back`() {
        val directory = tempFolder.newFolder()
        val sut = PaykitWalletStore(directory, FakeCipher())
        sut.acquire(NAMESPACE, owner)
        sut.commitIf(NAMESPACE, owner, listOf(put("a", "x")))
        val file = PaykitJsonFile(sut.file("sends.json"), String.serializer(), store = sut) { "" }
        file.save("before")

        sut.delete()

        assertFailsWith<IllegalStateException> { file.save("after") }
        assertFalse(directory.exists())
    }

    @Test
    fun `a revoked handle leaves the store to the next one and changes nothing in it`() {
        val store = newStore(tempFolder.newFolder())
        val closed = PaykitWalletStoreHandle(store)
        val next = PaykitWalletStoreHandle(store)
        assertTrue(closed.acquire(NAMESPACE, owner))
        assertFalse(next.acquire(NAMESPACE, otherOwner))

        closed.revoke()

        assertTrue(next.acquire(NAMESPACE, otherOwner))
        assertTrue(next.commitIf(NAMESPACE, otherOwner, listOf(put("a", "next"))))
        assertFalse(closed.commitIf(NAMESPACE, owner, listOf(put("a", "late"))))
        assertFailsWith<StorageException.Unavailable> { closed.acquire("other", owner) }
        closed.release(NAMESPACE, owner)
        assertTrue(next.commitIf(NAMESPACE, otherOwner, listOf(put("b", "next"))))
        assertContentEquals("next".encodeToByteArray(), next.get(NAMESPACE, key("a")))

        store.delete()
        assertFailsWith<StorageException.Unavailable> { closed.get(NAMESPACE, key("a")) }
        assertFalse(store.exists)
    }

    private fun newStore(directory: File = tempFolder.root) = PaykitWalletStore(directory, FakeCipher())

    private fun key(value: String) = value.encodeToByteArray()

    private fun String.raw() = toByteArray(Charsets.ISO_8859_1)

    private fun ByteArray.decodeToRaw() = toString(Charsets.ISO_8859_1)

    private fun String.hex() = raw().toHex()

    private fun put(key: String, value: String) = StoreWrite.Put(key(key), value.encodeToByteArray())

    private class FakeCipher(private val mask: Int = 0x33) : PaykitStoreCipher {
        var forgotten = false

        override fun seal(data: ByteArray) = byteArrayOf(mask.toByte()) + data.map { (it.toInt() xor mask).toByte() }

        var openError: Throwable? = null

        override fun open(data: ByteArray): ByteArray {
            openError?.let { throw it }
            if (data.first().toInt() != mask) throw AEADBadTagException()
            return data.drop(1).map { (it.toInt() xor mask).toByte() }.toByteArray()
        }

        override fun forget() = run { forgotten = true }
    }
}
