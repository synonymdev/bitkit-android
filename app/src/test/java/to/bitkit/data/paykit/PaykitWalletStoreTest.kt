package to.bitkit.data.paykit

import android.database.sqlite.SQLiteDatabase
import com.synonym.paykit.StorageException
import com.synonym.paykit.StoreWrite
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.ext.toHex
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitJsonFile
import to.bitkit.services.paykit.PaykitMethodAttempt
import to.bitkit.services.paykit.PaykitMethodJournal
import to.bitkit.services.paykit.PaykitRailOnchainSend
import to.bitkit.services.paykit.PaykitRailOnchainSends
import java.io.File
import java.nio.ByteBuffer
import java.security.ProviderException
import java.util.Locale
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

        /** Long enough for a deletion that waits for nothing to end. */
        private const val DELETION_MS = 200L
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
    fun `only writes that Paykit made count`() {
        val sut = newStore()
        sut.acquire(NAMESPACE, owner)
        assertTrue(sut.commitIf(NAMESPACE, owner, listOf(put("a", "1"), put("b", "2"))))
        assertEquals(1L, sut.writes.value)

        assertFalse(sut.commitIf(NAMESPACE, ByteArray(16) { 9 }, listOf(put("a", "3"))))
        sut.get(NAMESPACE, key("a"))
        assertEquals(1L, sut.writes.value)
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
        assertEquals(emptyList(), scan("", limit = 0u))
    }

    // A search that reads every key gets slower with each payment.
    @Test
    fun `scans and prefix deletes look their keys up in the primary key`() {
        newStore().get(NAMESPACE, key("a"))
        val database = File(tempFolder.root, "paykit.sqlite").path
        val range = listOf("(namespace=? AND key>? AND key<?)")
        val openRange = listOf("(namespace=? AND key>?)")

        SQLiteDatabase.openDatabase(database, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            // What each step of the search looks up, without how this SQLite words the rest.
            fun lookups(sql: String) = db.rawQuery("EXPLAIN QUERY PLAN $sql", null).use { cursor ->
                generateSequence { if (cursor.moveToNext()) cursor.getString(3) else null }
                    .map { "(${it.substringAfter("(", "")}" }.toList()
            }

            for (after in listOf(null, "b", "b/1")) {
                val sql = PaykitWalletStore.scanSql(key("b/"), after?.let(::key))
                assertEquals(range, lookups(sql), "after '$after'")
                // Beside a second lower bound, which the plan doesn't show, each page starts at the prefix again.
                assertEquals(1, Regex("key >").findAll(sql).count(), "after '$after'")
            }
            assertEquals(range, lookups(PaykitWalletStore.deletePrefixSql(key("b/"))))
            // No key comes behind these prefixes.
            for (prefix in listOf("", "\u00FF\u00FF")) {
                assertEquals(openRange, lookups(PaykitWalletStore.scanSql(prefix.raw(), null)), "'${prefix.hex()}'")
                assertEquals(openRange, lookups(PaykitWalletStore.deletePrefixSql(prefix.raw())), "'${prefix.hex()}'")
            }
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
        database(directory).use { it.execSQL("UPDATE entries SET namespace = 'other'") }

        assertFailsWith<StorageException.Corrupt> { newStore(directory).get("other", key("a")) }
    }

    @Test
    fun `a value moved to another key reads as corrupt`() {
        val directory = tempFolder.newFolder()
        val sut = newStore(directory)
        sut.acquire(NAMESPACE, owner)
        sut.commitIf(NAMESPACE, owner, listOf(put("a", "x")))
        database(directory).use { it.execSQL("UPDATE entries SET key = ?", arrayOf(key("b"))) }

        assertFailsWith<StorageException.Corrupt> { sut.get(NAMESPACE, key("b")) }
        assertFailsWith<StorageException.Corrupt> { sut.scan(NAMESPACE, key(""), null, 10u) }
    }

    @Test
    fun `a Keystore that fails to open the store's key reads as unavailable, not corrupt, and is asked again`() {
        val directory = tempFolder.newFolder()
        newStore(directory).run {
            acquire(NAMESPACE, owner)
            commitIf(NAMESPACE, owner, listOf(put("a", "x")))
            release(NAMESPACE, owner)
        }
        val cipher = FakeCipher()
        val sut = PaykitWalletStore(directory, cipher)
        sut.acquire(NAMESPACE, owner)
        cipher.openError = ProviderException("keystore busy")

        assertFailsWith<StorageException.Unavailable> { sut.get(NAMESPACE, key("a")) }
        assertFailsWith<StorageException.Unavailable> { sut.commitIf(NAMESPACE, owner, listOf(put("a", "y"))) }

        cipher.openError = null
        assertContentEquals(key("x"), sut.get(NAMESPACE, key("a")))
    }

    // One payment reads hundreds of values, and a call to the Keystore takes about a millisecond.
    @Test
    fun `a store asks the Keystore once, when it opens`() {
        val directory = tempFolder.newFolder()
        newStore(directory).run {
            acquire(NAMESPACE, owner)
            commitIf(NAMESPACE, owner, listOf(put("a", "x"), put("b", "y")))
            release(NAMESPACE, owner)
        }
        val cipher = FakeCipher()
        val sut = PaykitWalletStore(directory, cipher)
        sut.acquire(NAMESPACE, owner)

        assertContentEquals(key("x"), sut.get(NAMESPACE, key("a")))
        assertEquals(listOf("x", "y"), sut.scan(NAMESPACE, key(""), null, 10u).map { it.value.decodeToString() })
        sut.commitIf(NAMESPACE, owner, listOf(put("c", "z")))
        assertContentEquals(key("z"), sut.get(NAMESPACE, key("c")))

        assertEquals(1, cipher.opens)
        assertEquals(0, cipher.seals)
    }

    @Test
    fun `a wrong or missing key leaves the store as it is`() {
        val directory = tempFolder.newFolder()
        newStore(directory).run {
            acquire(NAMESPACE, owner)
            commitIf(NAMESPACE, owner, listOf(put("a", "x"), put("b", "y")))
            release(NAMESPACE, owner)
        }
        val before = entries(directory)
        val dataKey = dataKeys(directory).single()
        fun assertRefused(sut: PaykitWalletStore) {
            assertTrue(sut.acquire(NAMESPACE, owner))
            assertFailsWith<StorageException.Corrupt> { sut.get(NAMESPACE, key("a")) }
            assertFailsWith<StorageException.Corrupt> { sut.scan(NAMESPACE, key(""), null, 10u) }
            assertFailsWith<StorageException.Corrupt> { sut.commitIf(NAMESPACE, owner, listOf(put("a", "z"))) }
            sut.release(NAMESPACE, owner)
        }

        assertRefused(PaykitWalletStore(directory, FakeCipher(mask = 0x5A)))
        assertEquals(before, entries(directory))
        assertEquals(dataKey, dataKeys(directory).single())
        val values = newStore(directory).scan(NAMESPACE, key(""), null, 10u).map { it.value.decodeToString() }
        assertEquals(listOf("x", "y"), values)

        database(directory).use { it.execSQL("DELETE FROM data_key") }
        assertRefused(newStore(directory))
        assertEquals(before, entries(directory))
        assertEquals(emptyList(), dataKeys(directory))
    }

    @Test
    fun `a store whose values the Keystore sealed one by one gets its own key and reads the same`() {
        val directory = tempFolder.newFolder()
        val values = (1..300).associate { "a/%03d".format(Locale.ROOT, it) to "value $it" }
        writeKeystoreSealed(directory, values)
        fun read(sut: PaykitWalletStore) = sut.scan(NAMESPACE, key("a/"), null, 1_000u)
            .associate { it.key.decodeToString() to it.value.decodeToString() }
        val before = entries(directory)

        // One value that doesn't open leaves all of them as they were.
        val failing = FakeCipher().apply { failsAfter = 200 }
        assertFailsWith<StorageException.Corrupt> { read(PaykitWalletStore(directory, failing)) }
        assertEquals(before, entries(directory))
        assertEquals(emptyList(), dataKeys(directory))

        assertEquals(values, read(newStore(directory)))
        val cipher = FakeCipher()
        assertEquals(values, read(PaykitWalletStore(directory, cipher)))
        assertEquals(1, cipher.opens)
    }

    @Test
    fun `only a store without values gets a new Keystore key`() {
        val directory = tempFolder.newFolder()
        writeKeystoreSealed(directory, mapOf("a" to "x"))
        val before = entries(directory)
        val cipher = FakeCipher().apply { hasKey = false }
        val sut = PaykitWalletStore(directory, cipher)

        assertFailsWith<StorageException.Unavailable> { sut.get(NAMESPACE, key("a")) }
        assertFalse(cipher.hasKey)
        assertEquals(before, entries(directory))
        assertEquals(emptyList(), dataKeys(directory))

        // The lookup works again.
        cipher.hasKey = true
        assertContentEquals(key("x"), sut.get(NAMESPACE, key("a")))

        val new = FakeCipher().apply { hasKey = false }
        assertNull(PaykitWalletStore(tempFolder.newFolder(), new).get(NAMESPACE, key("a")))
        assertTrue(new.hasKey)
    }

    @Test
    fun `the store after one set aside gets no new Keystore key until the wipe`() {
        val directory = tempFolder.newFolder()
        val cipher = FakeCipher()
        val sut = PaykitWalletStore(directory, cipher)
        sut.acquire(NAMESPACE, owner)
        sut.commitIf(NAMESPACE, owner, listOf(put("a", "x")))
        sut.setAside("app")
        cipher.hasKey = false

        assertFailsWith<StorageException.Unavailable> { sut.get(NAMESPACE, key("a")) }
        assertFalse(cipher.hasKey)

        // The lookup works again.
        cipher.hasKey = true
        assertNull(sut.get(NAMESPACE, key("a")))
        val aside = PaykitWalletStore(File("${directory.path}-removed/app"), cipher)
        assertContentEquals(key("x"), aside.get(NAMESPACE, key("a")))

        sut.wipe()
        cipher.hasKey = false
        assertNull(sut.get(NAMESPACE, key("a")))
        assertTrue(cipher.hasKey)
    }

    @Test
    fun `a damaged key of the store reads as corrupt and stays`() {
        val damages = mapOf<String, (ByteArray) -> ByteArray>(
            "changed" to { sealed -> sealed.copyOf().also { it[0] = (it[0] + 1).toByte() } },
            "of no bytes" to { FakeCipher().seal(ByteArray(0)) },
            "of 16 bytes" to { FakeCipher().seal(ByteArray(16)) },
        )
        for ((name, damage) in damages) {
            val directory = tempFolder.newFolder()
            newStore(directory).run {
                acquire(NAMESPACE, owner)
                commitIf(NAMESPACE, owner, listOf(put("a", "x")))
                release(NAMESPACE, owner)
            }
            val sealed = damage(dataKeys(directory).single().hexToByteArray())
            database(directory).use { it.execSQL("UPDATE data_key SET sealed = ?", arrayOf(sealed)) }
            val before = entries(directory)
            val sut = newStore(directory)
            sut.acquire(NAMESPACE, owner)

            assertFailsWith<StorageException.Corrupt>(name) { sut.commitIf(NAMESPACE, owner, listOf(put("b", "y"))) }
            assertFailsWith<StorageException.Corrupt>(name) { sut.get(NAMESPACE, key("a")) }

            assertEquals(before, entries(directory), name)
            assertEquals(listOf(sealed.toHexString(HexFormat.UpperCase)), dataKeys(directory), name)
        }
    }

    @Test
    fun `commits go to a write-ahead log, and another handle reads them`() {
        val directory = tempFolder.newFolder()
        val sut = newStore(directory)
        val other = newStore(directory)
        sut.acquire(NAMESPACE, owner)
        other.acquire("other", otherOwner)

        assertTrue(sut.commitIf(NAMESPACE, owner, listOf(put("a", "x"))))
        assertTrue(other.commitIf("other", otherOwner, listOf(put("a", "y"))))

        assertContentEquals(key("y"), sut.get("other", key("a")))
        assertContentEquals(key("x"), other.get(NAMESPACE, key("a")))
        assertTrue(File(directory, "paykit.sqlite-wal").length() > 0)

        other.release("other", otherOwner)
        sut.delete()
        assertFalse(sut.hasFiles)
    }

    // An empty store in its place forgets what was paid, and may be paid again.
    @Test
    fun `a damaged database stays and reads as corrupt every time it is opened`() {
        val damages = listOf<(ByteArray) -> Unit>(
            { it.fill(0x55, toIndex = 100) },
            { it.fill(0x55, fromIndex = 4096) },
        )
        for ((index, damage) in damages.withIndex()) {
            val directory = tempFolder.newFolder()
            newStore(directory).run {
                acquire(NAMESPACE, owner)
                commitIf(NAMESPACE, owner, (1..300).map { put("a/$it", "value $it") })
                release(NAMESPACE, owner)
            }
            // Moves what the log holds into the database's own file.
            texts(directory, "PRAGMA wal_checkpoint(TRUNCATE)")
            val file = File(directory, "paykit.sqlite")
            file.writeBytes(file.readBytes().also(damage))

            repeat(2) {
                val sut = newStore(directory)
                assertTrue(sut.acquire(NAMESPACE, owner))
                assertFailsWith<StorageException.Corrupt>("damage $index") {
                    sut.scan(NAMESPACE, key("a/"), null, 1_000u)
                }
                assertFailsWith<StorageException.Corrupt>("damage $index") {
                    sut.commitIf(NAMESPACE, owner, listOf(put("a/1", "new")))
                }
                sut.release(NAMESPACE, owner)
                assertTrue(sut.exists, "damage $index")
            }
            assertTrue(file.length() > 4096)
        }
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
    fun `a lasting file stays whatever becomes of the store, until the wipe`() {
        val directory = tempFolder.newFolder()
        val sut = PaykitWalletStore(directory, FakeCipher())
        val lasting = PaykitJsonFile(sut.lastingFile("left.json"), String.serializer()) { "" }
        val removals = listOf<() -> Unit>({ sut.delete() }, { sut.setAside("app") }, { sut.replace("app-1") })
        for ((index, remove) in removals.withIndex()) {
            sut.acquire(NAMESPACE, owner)
            sut.commitIf(NAMESPACE, owner, listOf(put("a", "x")))
            lasting.save("$index")

            remove()

            assertFalse(sut.exists)
            assertFalse(sut.file("left.json").exists())
            assertEquals("$index", lasting.load())
        }

        sut.wipe()

        assertEquals("", lasting.load())
        assertFalse(sut.lastingFile("left.json").exists())
    }

    @Test
    fun `a store that can't be opened makes way for the next one, which gets the files beside it`() {
        val directory = tempFolder.newFolder()
        fun aside(name: String) = File("${directory.path}-removed/$name")
        val cipher = FakeCipher()
        val sut = PaykitWalletStore(directory, cipher)
        fun write(value: String, owner: ByteArray) {
            assertTrue(sut.acquire(NAMESPACE, owner))
            assertTrue(sut.commitIf(NAMESPACE, owner, listOf(put("a", value))))
        }
        write("x", owner)
        sut.file("journal.json").writeText("payments")
        assertEquals("app-1", sut.asideName("app"))

        sut.replace("app-1")

        assertFalse(sut.exists)
        assertEquals(listOf("journal.json"), directory.list()?.toList())
        assertEquals("payments", sut.file("journal.json").readText())
        assertEquals("payments", File(aside("app-1"), "journal.json").readText())
        assertEquals("x", PaykitWalletStore(aside("app-1"), cipher).get(NAMESPACE, key("a"))?.decodeToString())

        // Killed before the files were copied: the next start brings them. Later ones change nothing any more.
        directory.deleteRecursively()
        sut.replace("app-1")
        assertEquals("payments", sut.file("journal.json").readText())
        write("y", otherOwner)
        sut.file("journal.json").writeText("more payments")
        sut.replace("app-1")
        assertEquals("more payments", sut.file("journal.json").readText())
        assertEquals("y", sut.get(NAMESPACE, key("a"))?.decodeToString())

        assertEquals("app-2", sut.asideName("app"))
        sut.replace("app-2")
        assertEquals("y", PaykitWalletStore(aside("app-2"), cipher).get(NAMESPACE, key("a"))?.decodeToString())
        sut.delete()
        assertTrue(aside("app-1").exists() && aside("app-2").exists())
        assertFalse(cipher.forgotten)
        sut.wipe()
        assertFalse(aside("app-1").exists() || aside("app-2").exists())
    }

    @Test
    fun `a closed database is opened anew from its file, and its writer stays`() {
        val directory = tempFolder.newFolder()
        val another = tempFolder.newFolder()
        for ((folder, value) in listOf(directory to "x", another to "y")) {
            newStore(folder).run {
                acquire(NAMESPACE, owner)
                commitIf(NAMESPACE, owner, listOf(put("a", value)))
                closeDatabase()
                release(NAMESPACE, owner)
            }
        }
        val sut = newStore(directory)
        assertTrue(sut.acquire(NAMESPACE, otherOwner))
        assertEquals("x", sut.get(NAMESPACE, key("a"))?.decodeToString())
        assertTrue(File(another, "paykit.sqlite").renameTo(File(directory, "paykit.sqlite")))
        assertEquals("x", sut.get(NAMESPACE, key("a"))?.decodeToString())

        sut.closeDatabase()

        assertEquals("y", sut.get(NAMESPACE, key("a"))?.decodeToString())
        assertTrue(sut.commitIf(NAMESPACE, otherOwner, listOf(put("a", "z"))))
        assertEquals("z", sut.get(NAMESPACE, key("a"))?.decodeToString())
    }

    // As SQLite hands a value out that it lacks the memory for. None is ever written empty.
    @Test
    fun `a value that comes out empty reads as unavailable, not corrupt`() {
        for (table in listOf("entries SET value", "data_key SET sealed")) {
            val directory = tempFolder.newFolder()
            newStore(directory).run {
                acquire(NAMESPACE, owner)
                commitIf(NAMESPACE, owner, listOf(put("a", "x")))
            }
            database(directory).use { it.execSQL("UPDATE $table = X''") }
            val sut = newStore(directory)

            assertFailsWith<StorageException.Unavailable>(table) { sut.get(NAMESPACE, key("a")) }
            assertFailsWith<StorageException.Unavailable>(table) { sut.scan(NAMESPACE, ByteArray(0), null, 1u) }
        }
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
    fun `a file next to the store is updated before the store is deleted, or not at all`() {
        val directory = tempFolder.newFolder()
        val sut = PaykitWalletStore(directory, FakeCipher())
        sut.acquire(NAMESPACE, owner)
        sut.commitIf(NAMESPACE, owner, listOf(put("a", "x")))
        val file = PaykitJsonFile(sut.file("sends.json"), String.serializer(), store = sut) { "" }
        file.save("before")
        val deletion = Thread { sut.delete() }

        val updated = file.update {
            deletion.start()
            deletion.join(DELETION_MS)
            assertTrue(deletion.isAlive)
            "$it, after"
        }
        deletion.join()

        assertEquals("before, after", updated)
        assertFalse(directory.exists())
        assertEquals("", file.update { it })
        assertFailsWith<IllegalStateException> { file.update { "late" } }
        assertFalse(directory.exists())
    }

    @Test
    fun `a file next to the store is read before the store is deleted`() {
        val sut = newStore(tempFolder.newFolder())
        open(sut)
        val deletion = Thread { sut.delete() }
        val file = PaykitJsonFile(sut.file("sends.json"), String.serializer(), store = sut) {
            deletion.start()
            deletion.join(DELETION_MS)
            assertTrue(deletion.isAlive)
            "nothing"
        }

        assertEquals("nothing", file.load())
        deletion.join()

        assertFalse(sut.hasFiles)
    }

    @Test
    fun `an attempt is changed before the store is deleted, and never brought back into the next one`() {
        val sut = newStore(tempFolder.newFolder())
        open(sut)
        val file = PaykitJsonFile(
            sut.file("attempts.json"),
            ListSerializer(PaykitMethodAttempt.serializer()),
            store = sut,
        ) { emptyList() }
        val journal = PaykitMethodJournal(file)
        journal.begin(attempt("first"))
        lateinit var next: Thread

        val changed = journal.update("first") {
            next = replacing(sut)
            it.copy(state = PaykitMethodAttempt.State.PAID)
        }
        next.join()

        assertEquals(PaykitMethodAttempt.State.PAID, changed?.state)
        assertEquals(emptyList(), journal.attempts())
        assertNull(journal.update("first") { it })
        assertEquals(attempt("second") to true, journal.begin(attempt("second")))
        assertEquals(listOf(attempt("second")), journal.attempts())
    }

    @Test
    fun `a send is begun or changed before the store is deleted, and never brought back into the next one`() {
        val sut = newStore(tempFolder.newFolder())
        open(sut)
        val records = MapSerializer(String.serializer(), PaykitRailOnchainSend.serializer())
        val sends = PaykitRailOnchainSends(PaykitJsonFile(sut.file("sends.json"), records, store = sut) { emptyMap() })
        val send = PaykitRailOnchainSend(PaykitRailOnchainSend.Route.SAVINGS, "address", 1_000uL, startedAtMs = 0L)
        lateinit var next: Thread

        sends.begin("attempt", send) {
            next = replacing(sut)
            true
        }
        next.join()
        assertNull(sends.send("attempt"))

        sends.begin("attempt", send) { true }
        val isChanged = sends.replace("attempt") {
            next = replacing(sut)
            it.copy(candidateTxid = "txid")
        }
        next.join()

        assertTrue(isChanged)
        assertNull(sends.send("attempt"))
        assertFalse(sends.replace("attempt") { it })
    }

    private fun open(store: PaykitWalletStore) {
        store.acquire(NAMESPACE, owner)
        store.commitIf(NAMESPACE, owner, listOf(put("a", "x")))
    }

    /** Deletes [store] and opens the next one in its place, which waits for the write under way to end. */
    private fun replacing(store: PaykitWalletStore) = Thread {
        store.delete()
        open(store)
    }.apply {
        start()
        join(DELETION_MS)
        assertTrue(isAlive)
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

    private fun database(directory: File) =
        SQLiteDatabase.openOrCreateDatabase(File(directory, "paykit.sqlite").path, null)

    /** Writes a store without a key of its own, each of whose values the Keystore sealed. */
    private fun writeKeystoreSealed(directory: File, values: Map<String, String>) = database(directory).use { db ->
        db.execSQL(
            "CREATE TABLE entries " +
                "(namespace TEXT NOT NULL, key BLOB NOT NULL, value BLOB NOT NULL, PRIMARY KEY (namespace, key))"
        )
        val name = key(NAMESPACE)
        values.forEach { (key, value) ->
            val bytes = key(key)
            val header = ByteBuffer.allocate(8 + name.size + bytes.size)
                .putInt(name.size).put(name).putInt(bytes.size).put(bytes).array()
            val sealed = FakeCipher().seal(header + key(value))
            db.execSQL("INSERT INTO entries VALUES (?, ?, ?)", arrayOf(NAMESPACE, bytes, sealed))
        }
    }

    private fun texts(directory: File, sql: String) = database(directory).use { db ->
        db.rawQuery(sql, null).use { generateSequence { if (it.moveToNext()) it.getString(0) else null }.toList() }
    }

    private fun entries(directory: File) = texts(directory, "SELECT namespace || hex(key) || hex(value) FROM entries")

    private fun dataKeys(directory: File) = texts(directory, "SELECT hex(sealed) FROM data_key")

    private fun key(value: String) = value.encodeToByteArray()

    private fun String.raw() = toByteArray(Charsets.ISO_8859_1)

    private fun ByteArray.decodeToRaw() = toString(Charsets.ISO_8859_1)

    private fun String.hex() = raw().toHex()

    private fun put(key: String, value: String) = StoreWrite.Put(key(key), value.encodeToByteArray())

    private fun attempt(attemptId: String) = PaykitMethodAttempt(
        attemptId = attemptId,
        endpoint = PaykitBitcoin.LIGHTNING_BOLT11,
        payload = "lnbcrt1",
        amountValue = "0.00001",
        rail = PaykitMethodAttempt.Rail.LIGHTNING,
        createdAtMs = 1L,
    )

    private class FakeCipher(private val mask: Int = 0x33) : PaykitStoreCipher {
        var forgotten = false
        var hasKey = true
        var seals = 0
        var opens = 0
        var openError: Throwable? = null
        var failsAfter = Int.MAX_VALUE

        private val tag = ByteArray(16) { mask.toByte() }

        override fun createKeyIfMissing() = run { hasKey = true }

        override fun seal(data: ByteArray): ByteArray {
            check(hasKey)
            seals++
            return tag + data.map { (it.toInt() xor mask).toByte() }
        }

        override fun open(data: ByteArray): ByteArray {
            openError?.let { throw it }
            check(hasKey)
            if (++opens > failsAfter || !data.copyOf(tag.size).contentEquals(tag)) throw AEADBadTagException()
            return data.drop(tag.size).map { (it.toInt() xor mask).toByte() }.toByteArray()
        }

        override fun forget() = run { forgotten = true }
    }
}
