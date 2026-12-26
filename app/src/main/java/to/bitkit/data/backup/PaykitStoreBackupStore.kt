package to.bitkit.data.backup

import com.synonym.paykit.WalletException
import com.synonym.vssclient.VssException
import com.synonym.vssclient.VssItem
import to.bitkit.models.PaykitStoreBackup
import to.bitkit.models.PaykitStoreCopy
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock

/** The backups of Paykit's store in the encrypted remote backup. They hold the app's keys: nothing here logs them. */
@Singleton
class PaykitStoreBackupStore @Inject constructor(
    private val client: VssBackupClient,
    private val clock: Clock,
) {
    companion object {
        private const val TAG = "PaykitStoreBackupStore"

        /** The server refuses a request above 20 MB, and an entry has to be read again within one request. */
        private const val MAX_BYTES = 15_000_000
    }

    /** The backup of [identity]'s store, or null when there is none. Throws while that can't be found out. */
    suspend fun load(identity: ByteArray): PaykitStoreCopy? = stored().copyOf(identity)

    /** As [load], but throws [WalletException.UpdateRequired] for a backup only a later version can read. */
    suspend fun loadOrRequireUpdate(identity: ByteArray): PaykitStoreCopy? {
        val backup = stored()
        if (backup.isFromLaterVersion) throw WalletException.UpdateRequired()
        return backup.copyOf(identity)
    }

    private suspend fun stored(): PaykitStoreBackup {
        client.ensureSetupForUpload()
        return PaykitStoreBackup.decode(fetch()?.value).also {
            if (it.isFromLaterVersion) {
                Logger.warn("Found a Paykit store backup only a later version can read", context = TAG)
            }
        }
    }

    /**
     * Uploads [copy] as [identity]'s, over the stored backup it has just read. It is left as it is when that one is
     * of a later version or from later in the app's feed: trying again changes none of that, so it is no failure. A
     * [copy] that is too large for the server, or no text, is one, as nothing holds what it adds. Returns whether it is
     * stored.
     */
    suspend fun save(identity: ByteArray, copy: PaykitStoreCopy): Boolean {
        client.ensureSetupForUpload()
        return replace(fetch()) { build(it, identity, copy) }
    }

    /**
     * Removes [identity]'s copy when it is of the app [appId], which ended. Another phone's app keeps its own, and one
     * from later in the app's feed than [generation] and [sequence] stays, as another phone made it.
     */
    suspend fun remove(identity: ByteArray, appId: ByteArray, generation: ULong, sequence: ULong) {
        client.ensureSetupForUpload()
        val item = fetch()
        if (PaykitStoreBackup.decode(item?.value).without(identity, appId, generation, sequence) == null) return
        replace(item) {
            PaykitStoreBackup.decode(it).without(identity, appId, generation, sequence)
                ?.encode(clock.now().toEpochMilliseconds())
                ?: throw PaykitStoreNotReplaced("It holds another phone's store")
        }
    }

    private suspend fun replace(item: VssItem?, build: (stored: ByteArray?) -> ByteArray): Boolean {
        // The client may call back on another thread each time.
        val stored = AtomicReference(item?.value)
        return client.putMerged(
            key = PaykitStoreBackup.KEY,
            seen = item?.let { MergedCopy.of(it.value, it.version) } ?: MergedCopy(version = 0),
            merge = { stored.set(it) },
            build = { build(stored.get()) },
        ).onFailure {
            if (it !is PaykitStoreNotReplaced) throw it
            Logger.warn("Kept the stored backup of the Paykit store", it, context = TAG)
        }.isSuccess
    }

    // One that can't be decrypted counts as none, as one that can't be decoded does. The client gives this error for
    // nothing else: a server that wasn't reached has others.
    private suspend fun fetch(): VssItem? = client.getObject(PaykitStoreBackup.KEY).getOrElse {
        if (it !is VssException.GetException) throw it
        Logger.warn("Skipped a stored Paykit store backup that can't be decrypted", context = TAG)
        null
    }

    private fun build(stored: ByteArray?, identity: ByteArray, copy: PaykitStoreCopy): ByteArray {
        val backup = PaykitStoreBackup.decode(stored).current()
        if (backup.isFromLaterVersion) throw PaykitStoreNotReplaced("A later version stored it")
        if (backup.isAheadOf(identity, copy)) throw PaykitStoreNotReplaced("It is from later in the app's feed")
        val bytes = backup.with(identity, copy).encode(clock.now().toEpochMilliseconds())
        if (bytes.size > MAX_BYTES) throw PaykitStoreTooLarge(bytes.size)
        return bytes
    }
}

private class PaykitStoreNotReplaced(message: String) : AppError(message)

class PaykitStoreTooLarge(size: Int) : AppError("The backup of the Paykit store is too large: '$size' bytes")
