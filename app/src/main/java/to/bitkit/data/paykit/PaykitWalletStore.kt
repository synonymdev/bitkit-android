package to.bitkit.data.paykit

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.synonym.paykit.StorageException
import com.synonym.paykit.StoreEntry
import com.synonym.paykit.StoreWrite
import com.synonym.paykit.WalletStore
import dagger.hilt.android.qualifiers.ApplicationContext
import to.bitkit.data.keychain.AndroidKeyStore
import to.bitkit.env.Env
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import javax.inject.Inject
import javax.inject.Singleton

/** Seals each stored value to this device, so a copied store can't be read anywhere else. */
interface PaykitStoreCipher {
    fun seal(data: ByteArray): ByteArray
    fun open(data: ByteArray): ByteArray
    fun forget()
}

class KeystorePaykitStoreCipher : PaykitStoreCipher {
    companion object {
        private const val ALIAS = "paykit-store"
    }

    private val keyStore by lazy { AndroidKeyStore(alias = ALIAS, isStrongBoxPreferred = false) }

    override fun seal(data: ByteArray): ByteArray = keyStore.encrypt(data)

    override fun open(data: ByteArray): ByteArray = keyStore.decrypt(data)

    // A new key, so the next seal works without a restart; nothing sealed with the old one is kept.
    override fun forget() = keyStore.resetEncryptionKey()
}

/**
 * Paykit's device store: SQLite under `noBackupFilesDir`, so system backups never carry it, with every value sealed by
 * a Keystore key that never leaves the device. Each namespace has one writer across threads and processes: the owner
 * holds a file lock, which the system drops when its process ends.
 */
@Singleton
class PaykitWalletStore internal constructor(
    private val directory: File,
    private val cipher: PaykitStoreCipher,
) : WalletStore {
    companion object {
        private const val DATABASE = "paykit.sqlite"
        private const val ENTRIES = "entries"
        private const val SCHEMA = "CREATE TABLE IF NOT EXISTS $ENTRIES " +
            "(namespace TEXT NOT NULL, key BLOB NOT NULL, value BLOB NOT NULL, PRIMARY KEY (namespace, key))"

        /** How long a write waits for another namespace's or process's commit before it fails as busy. */
        private const val BUSY_TIMEOUT_MS = 5000
    }

    @Inject
    constructor(@ApplicationContext context: Context) : this(
        directory = File(context.noBackupFilesDir, "paykit/${Env.network.name.lowercase()}"),
        cipher = KeystorePaykitStoreCipher(),
    )

    private class Writer(val owner: ByteArray, val lock: FileLock)

    private val writers = mutableMapOf<String, Writer>()
    private var openDatabase: SQLiteDatabase? = null

    /** A host file kept next to the store, so it goes with the store when the store is deleted. */
    fun file(name: String): File = File(directory, name)

    /** Whether a store was written on this device before, by this installation or copied in from elsewhere. */
    val exists: Boolean get() = File(directory, DATABASE).exists()

    // Reads hold the store's lock too, so a wipe never closes the database under one or a read reopens it after.
    @Synchronized
    override fun get(namespace: String, key: ByteArray): ByteArray? = storageCall {
        database().rawQuery(
            "SELECT value FROM $ENTRIES WHERE namespace = ? AND key = ${key.toBlobLiteral()}",
            arrayOf(namespace),
        ).use { if (it.moveToFirst()) unseal(key, it.getBlob(0)) else null }
    }

    @Synchronized
    override fun scan(namespace: String, prefix: ByteArray, after: ByteArray?, limit: UInt): List<StoreEntry> =
        storageCall {
            val prefixHex = prefix.toHexKey()
            // Without a start key every key counts, the empty key too.
            val afterClause = if (after == null) "" else "AND hex(key) > ? "
            val args = listOfNotNull(namespace, prefixHex.length.toString(), prefixHex, after?.toHexKey(), "$limit")
            database().rawQuery(
                "SELECT key, value FROM $ENTRIES WHERE namespace = ? AND substr(hex(key), 1, ?) = ? " +
                    "${afterClause}ORDER BY key LIMIT ?",
                args.toTypedArray(),
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        val key = cursor.getBlob(0)
                        add(StoreEntry(key, unseal(key, cursor.getBlob(1))))
                    }
                }
            }
        }

    @Synchronized
    override fun acquire(namespace: String, owner: ByteArray): Boolean {
        writers[namespace]?.let { return it.owner.contentEquals(owner) }
        val lock = storageCall {
            directory.mkdirs()
            val channel = RandomAccessFile(File(directory, "${namespace.encodeToByteArray().toHexKey()}.lock"), "rw")
                .channel
            val lock = runCatching { channel.tryLock() }.getOrElse {
                if (it !is OverlappingFileLockException) {
                    channel.close()
                    throw it
                }
                null
            }
            lock ?: channel.close()
            lock
        } ?: return false
        writers[namespace] = Writer(owner.copyOf(), lock)
        return true
    }

    @Synchronized
    override fun release(namespace: String, owner: ByteArray) {
        val writer = writers[namespace]?.takeIf { it.owner.contentEquals(owner) } ?: return
        storageCall { writer.lock.channel().close() }
        writers.remove(namespace)
    }

    @Synchronized
    override fun commitIf(namespace: String, owner: ByteArray, writes: List<StoreWrite>): Boolean {
        val writer = writers[namespace] ?: return false
        if (!writer.owner.contentEquals(owner) || !writer.lock.isValid) return false
        val db = storageCall { database().apply { beginTransaction() } }
        runCatching {
            writes.forEach { apply(db, namespace, it) }
            db.setTransactionSuccessful()
        }.onFailure {
            // The transaction rolls back, so nothing applied.
            runCatching { db.endTransaction() }
            throw StorageException.Unavailable()
        }
        runCatching { db.endTransaction() }.onFailure { throw StorageException.Unknown() }
        return true
    }

    /** Deletes the store and its key, for a wallet wipe or a store this installation did not enroll. */
    @Synchronized
    fun delete() {
        writers.values.forEach { runCatching { it.lock.channel().close() } }
        writers.clear()
        openDatabase?.close()
        openDatabase = null
        directory.deleteRecursively()
        cipher.forget()
    }

    @Synchronized
    private fun database(): SQLiteDatabase = openDatabase ?: run {
        directory.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(File(directory, DATABASE), null).apply {
            // Every namespace and process shares this file. A PRAGMA that returns a row runs as a query.
            rawQuery("PRAGMA busy_timeout = $BUSY_TIMEOUT_MS", null).use { it.moveToFirst() }
            execSQL(SCHEMA)
            execSQL("PRAGMA synchronous = FULL")
        }.also { openDatabase = it }
    }

    private fun apply(db: SQLiteDatabase, namespace: String, write: StoreWrite) {
        when (write) {
            is StoreWrite.Put -> db.execSQL(
                "INSERT OR REPLACE INTO $ENTRIES (namespace, key, value) VALUES (?, ?, ?)",
                arrayOf(namespace, write.key, cipher.seal(write.key.size.toBytes() + write.key + write.value)),
            )

            is StoreWrite.Delete -> db.execSQL(
                "DELETE FROM $ENTRIES WHERE namespace = ? AND key = ${write.key.toBlobLiteral()}",
                arrayOf(namespace),
            )

            is StoreWrite.DeletePrefix -> db.execSQL(
                "DELETE FROM $ENTRIES WHERE namespace = ? AND substr(hex(key), 1, ?) = ?",
                arrayOf<Any>(namespace, write.prefix.size * 2, write.prefix.toHexKey()),
            )
        }
    }

    private fun unseal(key: ByteArray, sealed: ByteArray): ByteArray {
        val opened = runCatching { cipher.open(sealed) }.getOrElse { throw StorageException.Corrupt() }
        if (opened.size < Int.SIZE_BYTES) throw StorageException.Corrupt()
        val keySize = opened.copyOfRange(0, Int.SIZE_BYTES).toInt()
        if (keySize != key.size || opened.size < Int.SIZE_BYTES + keySize) throw StorageException.Corrupt()
        if (!opened.copyOfRange(Int.SIZE_BYTES, Int.SIZE_BYTES + keySize).contentEquals(key)) {
            throw StorageException.Corrupt()
        }
        return opened.copyOfRange(Int.SIZE_BYTES + keySize, opened.size)
    }

    private inline fun <T> storageCall(block: () -> T): T = runCatching(block).getOrElse {
        if (it is StorageException) throw it
        throw StorageException.Unavailable()
    }
}

private fun ByteArray.toHexKey(): String = joinToString("") { "%02X".format(it) }

private fun ByteArray.toBlobLiteral(): String = "X'${toHexKey()}'"

private fun Int.toBytes(): ByteArray = ByteArray(Int.SIZE_BYTES) { (this shr (8 * (Int.SIZE_BYTES - 1 - it))).toByte() }

private fun ByteArray.toInt(): Int = fold(0) { acc, byte -> (acc shl 8) or (byte.toInt() and 0xFF) }
