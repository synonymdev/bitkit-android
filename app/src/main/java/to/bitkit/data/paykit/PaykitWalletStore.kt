package to.bitkit.data.paykit

import android.content.Context
import android.database.Cursor
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteFullException
import com.synonym.paykit.StorageException
import com.synonym.paykit.StoreEntry
import com.synonym.paykit.StoreWrite
import com.synonym.paykit.WalletStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import to.bitkit.data.keychain.AndroidKeyStore
import to.bitkit.env.Env
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.security.MessageDigest
import java.util.Locale
import javax.crypto.AEADBadTagException
import javax.inject.Inject
import javax.inject.Singleton

/** Seals the store's own key to this device, so a copied store can't be read anywhere else. */
interface PaykitStoreCipher {
    /** Only where nothing needs the key: a lookup that fails can read as a missing one, and a new key replaces it. */
    fun createKeyIfMissing()
    fun seal(data: ByteArray): ByteArray
    fun open(data: ByteArray): ByteArray
    fun forget()
}

class KeystorePaykitStoreCipher : PaykitStoreCipher {
    companion object {
        private const val ALIAS = "paykit-store"
    }

    private val keyStore by lazy {
        AndroidKeyStore(alias = ALIAS, isStrongBoxPreferred = false, createsKeyOnInit = false)
    }

    override fun createKeyIfMissing() = keyStore.createKeyIfMissing()

    override fun seal(data: ByteArray): ByteArray = keyStore.encrypt(data)

    override fun open(data: ByteArray): ByteArray = keyStore.decrypt(data)

    override fun forget() = keyStore.deleteKey()
}

/**
 * Paykit's device store: SQLite under `noBackupFilesDir`, so system backups never carry it, with every value sealed by
 * the store's own key, which is kept beside them, sealed by a Keystore key that never leaves the device. Each namespace
 * has one writer across threads and processes: the owner holds a file lock, which the system drops when its process
 * ends.
 */
@Singleton
class PaykitWalletStore internal constructor(
    private val directory: File,
    private val cipher: PaykitStoreCipher,
) : WalletStore {
    companion object {
        private const val DATABASE = "paykit.sqlite"
        private const val LOCK = ".lock"
        private const val ENTRIES = "entries"
        private const val SCHEMA = "CREATE TABLE IF NOT EXISTS $ENTRIES " +
            "(namespace TEXT NOT NULL, key BLOB NOT NULL, value BLOB NOT NULL, PRIMARY KEY (namespace, key))"

        /** One row: the key of every value in [ENTRIES], sealed by the Keystore. */
        private const val DATA_KEY = "data_key"
        private const val DATA_KEY_SCHEMA = "CREATE TABLE IF NOT EXISTS $DATA_KEY " +
            "(id INTEGER PRIMARY KEY CHECK (id = 1), sealed BLOB NOT NULL)"

        /** How long a write waits for another namespace's or process's commit before it fails as busy. */
        private const val BUSY_TIMEOUT_MS = 5000

        internal fun scanSql(prefix: ByteArray, after: ByteArray?): String =
            "SELECT key, value FROM $ENTRIES WHERE namespace = ? AND ${keyRange(prefix, after)} ORDER BY key LIMIT ?"

        internal fun deletePrefixSql(prefix: ByteArray): String =
            "DELETE FROM $ENTRIES WHERE namespace = ? AND ${keyRange(prefix)}"

        /**
         * The keys that start with [prefix], only those after [after] when it is given. SQLite finds these bounds in
         * the primary key, while a condition on a function of the key makes it read every key of the namespace.
         */
        private fun keyRange(prefix: ByteArray, after: ByteArray? = null): String {
            // Only one lower bound: beside a second one SQLite would start at the prefix again for every page. Hex
            // compares as the unsigned bytes do.
            val lower = if (after != null && after.toHexKey() >= prefix.toHexKey()) {
                "key > ${after.toBlobLiteral()}"
            } else {
                "key >= ${prefix.toBlobLiteral()}"
            }
            // The first key behind them. Without one, every later key starts with the prefix.
            val next = prefix.dropLastWhile { it == 0xFF.toByte() }.toByteArray()
            if (next.isEmpty()) return lower
            next[next.lastIndex]++
            return "$lower AND key < ${next.toBlobLiteral()}"
        }
    }

    @Inject
    constructor(@ApplicationContext context: Context) : this(
        directory = File(context.noBackupFilesDir, "paykit/${Env.network.name.lowercase(Locale.ROOT)}"),
        cipher = KeystorePaykitStoreCipher(),
    )

    private class Writer(val owner: ByteArray, val lock: FileLock)

    /** The store's own key is in memory only while its database is open. */
    private class OpenStore(val database: SQLiteDatabase, val cipher: PaykitDataCipher)

    private val _writes = MutableStateFlow(0L)

    /** How often Paykit wrote here since the app started, as it does with each message it read. */
    val writes = _writes.asStateFlow()

    private val writers = mutableMapOf<String, Writer>()
    private var openStore: OpenStore? = null

    /** The stores of apps that ended, each under its App ID, and those that couldn't be opened, each under its name. */
    private val asideDirectory = File("${directory.path}-removed")

    /** Where the files for the next store are gathered. */
    private val nextDirectory = File("${directory.path}-next")

    /** What stays when a store goes. */
    private val lastingDirectory = File("${directory.path}-left")

    /** A host file kept next to the store, so it goes with the store when the store is deleted. */
    fun file(name: String): File = File(directory, name)

    /** A host file that stays when a store is deleted or set aside, until the wallet is wiped. */
    fun lastingFile(name: String): File = File(lastingDirectory, name)

    private val filesLock = Any()

    /** Whether a store was written on this device before, by this installation or copied in from elsewhere. */
    val exists: Boolean get() = File(directory, DATABASE).exists()

    /** Whether anything of a store is there, as also after a [delete] that failed on a file next to the database. */
    val hasFiles: Boolean get() = directory.exists()

    // Reads hold the store's lock too, so a wipe never closes the database under one or a read reopens it after.
    @Synchronized
    override fun get(namespace: String, key: ByteArray): ByteArray? = storageCall {
        database().rawQuery(
            "SELECT value FROM $ENTRIES WHERE namespace = ? AND key = ${key.toBlobLiteral()}",
            arrayOf(namespace),
        ).use { if (it.moveToFirst()) unseal(namespace, key, it.getSealed(0)) else null }
    }

    @Synchronized
    override fun scan(namespace: String, prefix: ByteArray, after: ByteArray?, limit: UInt): List<StoreEntry> =
        storageCall {
            database().rawQuery(
                scanSql(prefix, after),
                arrayOf(namespace, "$limit"),
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        val key = cursor.getBlob(0)
                        add(StoreEntry(key, unseal(namespace, key, cursor.getSealed(1))))
                    }
                }
            }
        }

    @Synchronized
    override fun acquire(namespace: String, owner: ByteArray): Boolean {
        writers[namespace]?.let { return it.owner.contentEquals(owner) }
        val lock = storageCall {
            directory.mkdirs()
            // Hashed, so a long namespace still names a file the system accepts.
            val lockName = MessageDigest.getInstance("SHA-256").digest(namespace.encodeToByteArray()).toHexKey()
            val channel = RandomAccessFile(File(directory, "$lockName$LOCK"), "rw")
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
        // Removed first: a close that fails leaves no writer behind that would refuse the next acquire.
        writers.remove(namespace)
        storageCall { writer.lock.channel().close() }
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
            if (it is SQLiteFullException) throw StorageException.Full()
            if (it is SQLiteDatabaseCorruptException) throw StorageException.Corrupt()
            throw StorageException.Unavailable()
        }
        val end = runCatching { db.endTransaction() }
        // Also one that may not have applied, as what was read before can be out of date.
        _writes.update { it + 1 }
        end.onFailure { throw StorageException.Unknown() }
        return true
    }

    /**
     * Deletes the store, and its key unless a store set aside needs it, for one this installation did not enroll. Fails
     * when some of it is left, which nothing opens any more.
     */
    @Synchronized
    fun delete() = synchronized(filesLock) {
        close()
        val isDeleted = directory.deleteRecursively()
        if (!asideDirectory.exists()) cipher.forget()
        check(isDeleted) { "Failed to delete the Paykit store" }
    }

    /**
     * Moves the store out of the way of the next one. It stays under [appId], with its files and its key, until the
     * wallet is wiped. Without a store, or once one is there under [appId], nothing is moved.
     */
    @Synchronized
    fun setAside(appId: String) = synchronized(filesLock) { moveAside(File(asideDirectory, appId)) }

    private fun moveAside(target: File) {
        if (!exists || target.exists()) return
        close()
        asideDirectory.mkdirs()
        check(directory.renameTo(target)) { "Failed to set the Paykit store aside" }
    }

    /** A name no store is kept under yet, for one of the app [appId]. */
    fun asideName(appId: String): String =
        generateSequence(1) { it + 1 }.map { "$appId-$it" }.first { !File(asideDirectory, it).exists() }

    /**
     * Moves a store that can't be opened out of the way of the next one, as [setAside] does, and leaves that one a copy
     * of the files beside it. Where it is there under [name] already, only what is missing of that is done.
     */
    @Synchronized
    fun replace(name: String) = synchronized(filesLock) {
        val aside = File(asideDirectory, name)
        moveAside(aside)
        if (!directory.exists() && aside.exists()) copyFiles(aside)
    }

    // Into another directory first, so what a kill left of the copy never counts as all of it.
    private fun copyFiles(from: File) {
        nextDirectory.deleteRecursively()
        check(nextDirectory.mkdirs()) { "Failed to make the next Paykit store" }
        checkNotNull(from.listFiles()) { "Failed to list the files of a Paykit store" }
            .filterNot { it.name.startsWith(DATABASE) || it.name.endsWith(LOCK) }
            .forEach { file ->
                File(nextDirectory, file.name).outputStream().use { copy ->
                    file.inputStream().use { it.copyTo(copy) }
                    copy.fd.sync()
                }
            }
        check(nextDirectory.renameTo(directory)) { "Failed to put the next Paykit store in place" }
    }

    /** Closes the database, so the next read opens its file anew. */
    @Synchronized
    fun closeDatabase() {
        openStore?.database?.close()
        openStore = null
    }

    /**
     * Deletes every store, the lasting files and the key, for a wallet wipe. Fails when some of it is left. Nothing can
     * read a store without the key.
     */
    @Synchronized
    fun wipe() = synchronized(filesLock) {
        close()
        val areDeleted = listOf(asideDirectory, nextDirectory, lastingDirectory, directory)
            .map { it.deleteRecursively() }
        cipher.forget()
        check(areDeleted.all { it }) { "Failed to delete the Paykit stores" }
    }

    private fun close() {
        writers.values.forEach { runCatching { it.lock.channel().close() } }
        writers.clear()
        closeDatabase()
    }

    /** Runs [block] under the lock a deletion takes, so the files next to the store stay as they are for all of it. */
    fun <T> withFiles(block: () -> T): T = synchronized(filesLock) { block() }

    /**
     * Writes a file next to the store under the lock its deletion takes, so no write lands in a deleted store. One that
     * took the place of another, see [replace], has these files before its database.
     */
    fun writeFile(block: () -> Unit) = synchronized(filesLock) {
        check(hasFiles) { "Failed to write next to a deleted Paykit store" }
        block()
    }

    private fun database(): SQLiteDatabase = store().database

    @Synchronized
    private fun store(): OpenStore = openStore ?: run {
        directory.mkdirs()
        // With a write-ahead log a commit syncs one file instead of two or three, and is as durable.
        val params = SQLiteDatabase.OpenParams.Builder()
            .addOpenFlags(SQLiteDatabase.CREATE_IF_NECESSARY)
            .setJournalMode("WAL")
            .setSynchronousMode("FULL")
            // Android's own handler deletes a damaged database, and an empty one in its place forgets what was paid.
            .setErrorHandler {}
            .build()
        val db = SQLiteDatabase.openDatabase(File(directory, DATABASE), params)
        runCatching {
            // Every namespace and process shares this file. A PRAGMA that returns a row runs as a query.
            db.rawQuery("PRAGMA busy_timeout = $BUSY_TIMEOUT_MS", null).use { it.moveToFirst() }
            db.execSQL(SCHEMA)
            db.execSQL(DATA_KEY_SCHEMA)
            OpenStore(db, savedCipher(db) ?: newCipher(db))
        }.onFailure { db.close() }.getOrThrow().also { openStore = it }
    }

    private fun savedCipher(db: SQLiteDatabase): PaykitDataCipher? =
        db.rawQuery("SELECT sealed FROM $DATA_KEY", null).use { if (it.moveToFirst()) it.getSealed(0) else null }
            ?.let {
                val key = opened { cipher.open(it) }
                if (key.size != PaykitDataCipher.KEY_LENGTH) throw StorageException.Corrupt()
                PaykitDataCipher(key)
            }

    /** Makes the store's own key and saves it before the first value sealed with it. No other key ever replaces it. */
    private fun newCipher(db: SQLiteDatabase): PaykitDataCipher {
        db.beginTransaction()
        return try {
            // Another process may have made it by now.
            val new = savedCipher(db) ?: run {
                // Values without the store's own key, and a store set aside, still need the Keystore key they have.
                val isKeyNeeded = DatabaseUtils.queryNumEntries(db, ENTRIES) > 0 || asideDirectory.exists()
                if (!isKeyNeeded) cipher.createKeyIfMissing()
                val key = PaykitDataCipher.newKey()
                db.execSQL("INSERT INTO $DATA_KEY (id, sealed) VALUES (1, ?)", arrayOf(cipher.seal(key)))
                PaykitDataCipher(key).also { sealAgain(db, it) }
            }
            db.setTransactionSuccessful()
            new
        } finally {
            db.endTransaction()
        }
    }

    /** In a store that had no key of its own, the Keystore sealed each value. */
    private fun sealAgain(db: SQLiteDatabase, new: PaykitDataCipher) =
        db.rawQuery("SELECT rowid, value FROM $ENTRIES ORDER BY rowid", null).use {
            while (it.moveToNext()) {
                val sealed = it.getSealed(1)
                val value = opened { cipher.open(sealed) }
                db.execSQL("UPDATE $ENTRIES SET value = ? WHERE rowid = ?", arrayOf(new.seal(value), it.getLong(0)))
            }
        }

    private fun apply(db: SQLiteDatabase, namespace: String, write: StoreWrite) {
        when (write) {
            is StoreWrite.Put -> db.execSQL(
                "INSERT OR REPLACE INTO $ENTRIES (namespace, key, value) VALUES (?, ?, ?)",
                arrayOf(namespace, write.key, store().cipher.seal(header(namespace, write.key) + write.value)),
            )

            is StoreWrite.Delete -> db.execSQL(
                "DELETE FROM $ENTRIES WHERE namespace = ? AND key = ${write.key.toBlobLiteral()}",
                arrayOf(namespace),
            )

            is StoreWrite.DeletePrefix -> db.execSQL(deletePrefixSql(write.prefix), arrayOf(namespace))
        }
    }

    // Each sealed value names its namespace and key, so a row moved to another namespace or key reads as corrupt.
    private fun header(namespace: String, key: ByteArray): ByteArray {
        val name = namespace.encodeToByteArray()
        return name.size.toBytes() + name + key.size.toBytes() + key
    }

    private fun unseal(namespace: String, key: ByteArray, sealed: ByteArray): ByteArray {
        val opened = opened { store().cipher.open(sealed) }
        val header = header(namespace, key)
        if (opened.size < header.size || !opened.copyOfRange(0, header.size).contentEquals(header)) {
            throw StorageException.Corrupt()
        }
        return opened.copyOfRange(header.size, opened.size)
    }

    // None is ever written empty: SQLite hands one out when it lacks the memory for it.
    private fun Cursor.getSealed(column: Int): ByteArray =
        getBlob(column)?.takeIf { it.isNotEmpty() } ?: throw StorageException.Unavailable()

    private inline fun opened(open: () -> ByteArray): ByteArray = runCatching(open).getOrElse {
        // Only what fails authentication, or is too short to hold one, is corrupt; a Keystore that fails now may work
        // later.
        if (it is AEADBadTagException || it is IndexOutOfBoundsException) throw StorageException.Corrupt()
        throw StorageException.Unavailable()
    }

    private inline fun <T> storageCall(block: () -> T): T = runCatching(block).getOrElse {
        if (it is StorageException) throw it
        if (it is SQLiteDatabaseCorruptException) throw StorageException.Corrupt()
        throw StorageException.Unavailable()
    }
}

private fun ByteArray.toHexKey(): String = toHexString(HexFormat.UpperCase)

private fun ByteArray.toBlobLiteral(): String = "X'${toHexKey()}'"

private fun Int.toBytes(): ByteArray = ByteArray(Int.SIZE_BYTES) { (this shr (8 * (Int.SIZE_BYTES - 1 - it))).toByte() }
