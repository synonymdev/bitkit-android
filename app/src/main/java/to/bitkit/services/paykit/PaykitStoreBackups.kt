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
import to.bitkit.async.appScope
import to.bitkit.data.backup.PaykitStoreBackupStore
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitStoreCopy
import to.bitkit.services.paykit.PaykitWalletService.Companion.describe
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton

/** Has the store of the open Paykit wallet backed up when it changed. The backup repo uploads it. */
@Singleton
class PaykitStoreBackups @Inject constructor(
    private val remote: PaykitStoreBackupStore,
    @IoDispatcher ioDispatcher: CoroutineDispatcher,
) {
    companion object {
        private const val TAG = "PaykitStoreBackups"
    }

    /** Where a read of an app's feed ended. */
    private data class Cursor(val appId: String, val generation: ULong, val sequence: ULong)

    private class Read(val wallet: NativeWallet, val appId: ByteArray, val cursor: Cursor)

    private val scope = appScope(ioDispatcher, TAG)
    private val uploadMutex = Mutex()

    private val _changes = MutableStateFlow(0L)

    /** Moves on with every change the next upload has to carry. */
    val changes: StateFlow<Long> = _changes.asStateFlow()

    private val isPayScreenOpen = MutableStateFlow(false)

    // The last read that reached the end of the feed: a backup is told apart from an older one by where that was.
    @Volatile
    private var lastRead: Read? = null

    // Where the last backup asked for stood, so a read that brought nothing asks for none.
    @Volatile
    private var asked: Cursor? = null

    /** The user changed something in Paykit, or a payment ended: the store is backed up soon. */
    fun onChanged() = _changes.update { it + 1 }

    /** Notes where a read of [wallet]'s feed ended. The store is backed up when that is a new place. */
    suspend fun onRead(wallet: NativeWallet, report: WalletReceiveReport) {
        val isRotated = report.events.any { (it.data as? WalletEventData.Key)?.event is KeyEvent.Rotated }
        val isWhole = report.recordsUnlisted == null && !report.more && !report.stopped
        if (isWhole) {
            val appId = lastRead?.takeIf { it.wallet === wallet }?.appId
                ?: runSuspendCatching { wallet.appId() }.getOrElse {
                    Logger.warn("Failed to read which Paykit app to back up: '${describe(it)}'", context = TAG)
                    return
                }
            lastRead = Read(wallet, appId, Cursor(appId.toHex(), report.generation, report.sequence))
        }
        val cursor = lastRead?.cursor
        if (!isRotated && (!isWhole || cursor == asked)) return
        asked = cursor
        onChanged()
    }

    /** No backup starts while the Pay screen is open, so none holds a payment up. */
    fun setPayScreenOpen(isOpen: Boolean) = isPayScreenOpen.update { isOpen }

    /**
     * Uploads the store as it is now. When Paykit can't back it up, as once the wallet closed, the stored backup stays
     * as it is, and the next read or change asks for another; only an upload the server didn't take fails.
     */
    suspend fun upload() {
        isPayScreenOpen.first { !it }
        // It goes on when its caller ends, as at a reset, whose own last upload then waits for it. It keeps the
        // caller's context, which holds it to the wallet whose backup this is.
        scope.async(currentCoroutineContext().minusKey(Job)) { uploadMutex.withLock { uploadStore() } }.await()
    }

    /** The app [appId] of [identity] ended for good: its backup goes, and no upload brings it back. */
    suspend fun remove(identity: ByteArray, appId: ByteArray) = uploadMutex.withLock {
        lastRead = null
        asked = null
        remote.remove(identity, appId)
    }

    private suspend fun uploadStore() {
        val read = lastRead ?: return
        val data = runSuspendCatching { read.wallet.backup() to read.wallet.identity() }.getOrElse {
            Logger.warn("Failed to back up the Paykit store: '${describe(it)}'", context = TAG)
            // Later the same call may pass, so the next read asks again also where nothing new was in it.
            if (isPassing(it)) asked = null
            return
        }
        val (bytes, identity) = data
        remote.save(identity, PaykitStoreCopy(read.appId, read.cursor.generation, read.cursor.sequence, bytes))
    }

    private fun isPassing(error: Throwable): Boolean = error is WalletException.Closed ||
        error is WalletException.RetryLater ||
        error is WalletException.NotSent ||
        error is WalletException.OutcomeUnknown
}
