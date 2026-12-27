package to.bitkit.services.paykit

import com.synonym.paykit.KeyEvent
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.WalletEventData
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletReceiveReport
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import to.bitkit.async.appScope
import to.bitkit.data.backup.PaykitStoreBackupStore
import to.bitkit.data.backup.PaykitStoreTooLarge
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.fromBase64
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitStoreCopy
import to.bitkit.services.paykit.PaykitWalletService.Companion.describe
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/** Has the store of the open Paykit wallet backed up when it changed. The backup repo uploads it. */
@Singleton
class PaykitStoreBackups internal constructor(
    private val remote: PaykitStoreBackupStore,
    /**
     * The hash of the copy this phone stored last, or restored since, and after it those of the uploads since that got
     * no answer, as any of them may be stored. Empty once another phone goes on with the wallet.
     */
    private val sent: PaykitJsonFile<List<String>>,
    private val keychain: Keychain,
    ioDispatcher: CoroutineDispatcher,
) {
    companion object {
        private const val TAG = "PaykitStoreBackups"
        private const val SENT_FILE = "backed-up.json"

        /** How many copies are noted while no upload gets an answer, as without a connection. */
        private const val MAX_SENT = 50

        private const val SEPARATOR = ","
    }

    @Inject
    constructor(
        remote: PaykitStoreBackupStore,
        store: PaykitWalletStore,
        keychain: Keychain,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        remote,
        PaykitJsonFile(store.file(SENT_FILE), ListSerializer(String.serializer()), store = store) { emptyList() },
        keychain,
        ioDispatcher,
    )

    /** Where a read of an app's feed ended. */
    private data class Cursor(val appId: String, val generation: ULong, val sequence: ULong)

    private class Read(val wallet: NativeWallet, val appId: ByteArray, val cursor: Cursor) {
        fun isBefore(other: Read?): Boolean = other?.wallet === wallet &&
            compareValuesBy(cursor, other.cursor, Cursor::generation, Cursor::sequence) < 0
    }

    private val scope = appScope(ioDispatcher, TAG)
    private val uploadMutex = Mutex()

    private val _changes = MutableStateFlow(0L)

    /** Moves on with every change the next upload has to carry. */
    val changes: StateFlow<Long> = _changes.asStateFlow()

    private val isPayScreenOpen = MutableStateFlow(false)

    private val readLock = Any()

    // The last read that reached the end of the feed: a backup is told apart from an older one by where that was.
    @Volatile
    private var lastRead: Read? = null

    // Where the last backup asked for stood, so a read that brought nothing asks for none.
    @Volatile
    private var asked: Cursor? = null

    // Whether the last upload was refused for its size, and how often older payments moved. Under [readLock].
    private var isTooLarge = false
    private var historyMoves = 0

    /** The user changed something in Paykit, or a payment ended: the store is backed up soon. */
    fun onChanged() = _changes.update { it + 1 }

    /**
     * Older payments moved out of the store, so one that was too large for its backup may fit now, and is backed up
     * again. Any other one is with its next change.
     */
    fun onHistoryMoved() = synchronized(readLock) {
        historyMoves++
        if (isTooLarge) onChanged()
    }

    /** Notes where a read of [wallet]'s feed ended. The store is backed up when that is a new place. */
    suspend fun onRead(wallet: NativeWallet, report: WalletReceiveReport) {
        val isRotated = report.events.any { (it.data as? WalletEventData.Key)?.event is KeyEvent.Rotated }
        val isWhole = report.recordsUnlisted == null && !report.more && !report.stopped
        val read = if (isWhole) {
            val appId = lastRead?.takeIf { it.wallet === wallet }?.appId
                ?: runSuspendCatching { wallet.appId() }.getOrElse {
                    Logger.warn("Failed to read which Paykit app to back up: '${describe(it)}'", context = TAG)
                    return
                }
            Read(wallet, appId, Cursor(appId.toHex(), report.generation, report.sequence))
        } else {
            null
        }
        val isDue = synchronized(readLock) {
            // Two reads of a wallet can run at once, and the older one can come here last.
            if (read != null && !read.isBefore(lastRead)) lastRead = read
            val cursor = lastRead?.cursor
            (isRotated || isWhole && cursor != asked).also { if (it) asked = cursor }
        }
        if (isDue) onChanged()
    }

    /** Whether [copy] is the one this phone stored last, or restored since, and no other phone goes on with the app. */
    fun isOwn(copy: PaykitStoreCopy): Boolean = runCatching { isOwn(copy.data, sent.load()) }
        .onFailure { Logger.warn("Failed to read which Paykit backup is this phone's", it, context = TAG) }
        .getOrDefault(false)

    /** This phone goes on with the app of [copy], which it restored from the backup. */
    fun onRestored(copy: PaykitStoreCopy) = synchronized(readLock) { changeSent { listOf(hash(copy.data)) } }

    /**
     * The user deleted the profile, whose app is over on this phone: nothing of its store is uploaded any more, and
     * what was, also without an answer, is never restored here, see [isOfDeletedProfile].
     */
    suspend fun onProfileDeleted() {
        val copies = synchronized(readLock) {
            forgetReads()
            runCatching { sent.load() }.getOrDefault(emptyList())
        }
        if (copies.isEmpty()) return
        // A deletion goes on without the note: the app then comes back from its backup.
        runSuspendCatching {
            val noted = (deletedCopies() + copies).distinct().joinToString(SEPARATOR)
            keychain.upsertString(Keychain.Key.PAYKIT_DELETED_PROFILE_BACKUPS.name, noted)
        }.onFailure { Logger.warn("Failed to note the backups of a deleted profile's app", it, context = TAG) }
    }

    /** Whether this phone stored [copy] before the user deleted its profile here. */
    fun isOfDeletedProfile(copy: PaykitStoreCopy): Boolean = isOwn(copy.data, deletedCopies())

    // Beside the keys, so the note outlasts the store and goes with a wipe: the wallet restored then has the app back.
    private fun deletedCopies(): List<String> =
        keychain.loadString(Keychain.Key.PAYKIT_DELETED_PROFILE_BACKUPS.name)?.split(SEPARATOR).orEmpty()

    /** Another phone goes on with the wallet, so no stored backup is this phone's any more. */
    fun forgetSent() = synchronized(readLock) { changeSent { emptyList() } }

    private fun hash(data: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(data).toHex()

    // A copy of version 1 is of the bytes that it holds as Base64. Decoding a large store takes a lot of memory.
    private fun isOwn(data: ByteArray, sent: List<String>): Boolean = when {
        sent.isEmpty() -> false
        hash(data) in sent -> true
        else -> runCatching { hash(data.decodeToString().fromBase64()) in sent }.getOrDefault(false)
    }

    // A backup matters more than its note: without one, the user is asked before the phone goes on from it.
    private fun changeSent(change: (List<String>) -> List<String>) {
        val hashes = runCatching { sent.load() }.getOrDefault(emptyList())
        val changed = change(hashes)
        if (changed == hashes) return
        runCatching { sent.save(changed) }
            .onFailure { Logger.warn("Failed to note a Paykit backup as this phone's", it, context = TAG) }
    }

    /** The store is gone or closed, or another phone goes on with it, so nothing read of it counts any more. */
    fun forgetReads() = synchronized(readLock) {
        lastRead = null
        asked = null
        isTooLarge = false
    }

    /** No backup starts while the Pay screen is open, so none holds a payment up. Its result page doesn't count. */
    fun setPayScreenOpen(isOpen: Boolean) = isPayScreenOpen.update { isOpen }

    suspend fun awaitPayScreenClosed() {
        isPayScreenOpen.first { !it }
    }

    /**
     * Uploads the store as it is now. Fails when Paykit can't back it up now, as while the wallet closes, or the server
     * didn't take it: the change then still waits for its backup, and the next open of the wallet asks again. Of a
     * closed wallet there is nothing to upload until then. What is stored stays once its app left or stopped.
     */
    suspend fun upload() {
        awaitPayScreenClosed()
        // It goes on when its caller ends, as at a reset, whose own last upload then waits for it. It keeps the
        // caller's context, which holds it to the wallet whose backup this is.
        scope.async(currentCoroutineContext().minusKey(Job)) { uploadMutex.withLock { uploadStore() } }.await()
    }

    /**
     * The app [appId] of [identity] ended for good: its backup goes, and no upload brings it back. One from later in
     * the app's feed than this phone read stays, as another phone made it. So does any while it isn't known how far
     * this phone read, as before the first read since the app started.
     */
    suspend fun remove(identity: ByteArray, appId: ByteArray) = uploadMutex.withLock {
        val read = lastRead?.cursor?.takeIf { it.appId == appId.toHex() }
        forgetReads()
        if (read == null) {
            Logger.info("Kept the backup of the Paykit store, which may be another phone's", context = TAG)
        } else {
            remote.remove(identity, appId, read.generation, read.sequence)
        }
    }

    private suspend fun uploadStore() {
        val read = lastRead ?: return
        val movesBefore = synchronized(readLock) { historyMoves }
        val data = runSuspendCatching { read.wallet.backup() to read.wallet.identity() }.getOrElse {
            Logger.warn("Failed to back up the Paykit store: '${describe(it)}'", context = TAG)
            if (it is WalletException.Recovery) return
            if (it is WalletException.Closed) synchronized(readLock) { asked = null }
            throw PaykitStoreNotBackedUp()
        }
        val (bytes, identity) = data
        val copy = PaykitStoreCopy(read.appId, read.cursor.generation, read.cursor.sequence, bytes)
        val hash = hash(copy.data)
        synchronized(readLock) {
            // Another phone went on with the wallet meanwhile, so the stored one is that phone's.
            val last = lastRead ?: return
            // This wallet closed, and the one that was read since is backed up itself.
            if (last.wallet !== read.wallet) return onChanged()
            changeSent { hashes ->
                val noted = hashes - hash + hash
                if (noted.size > MAX_SENT) noted.take(1) + noted.takeLast(MAX_SENT - 1) else noted
            }
        }
        val result = runSuspendCatching { remote.save(identity, copy) }
        synchronized(readLock) {
            // The store may be closed or gone by now, see [forgetReads].
            isTooLarge = lastRead?.cursor?.appId == read.cursor.appId &&
                result.exceptionOrNull() is PaykitStoreTooLarge
            // They moved after this copy was made.
            if (isTooLarge && historyMoves != movesBefore) onChanged()
        }
        val isStored = result.getOrThrow()
        synchronized(readLock) {
            changeSent { hashes -> if (isStored) hashes.filter { it == hash } else hashes - hash }
        }
    }
}

/** Paykit can't back its store up now. A later try may pass. */
class PaykitStoreNotBackedUp : AppError("Paykit can't back up its store now")
