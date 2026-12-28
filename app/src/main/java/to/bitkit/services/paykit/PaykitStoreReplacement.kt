package to.bitkit.services.paykit

import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import to.bitkit.ext.fromHex
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitStoreCopy
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.services.paykit.PaykitWalletService.Companion.describe
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger

/** The calls of Paykit, its store and its backups that a replacement makes, so it runs against fakes. */
interface PaykitStoreReplacementSteps<W> {
    suspend fun load(appId: ByteArray): W

    /** Has the next [load] open the store's file anew. */
    fun closeDatabase()

    /** True once in each start of the app, so a store that breaks every time can't have one replaced after another. */
    fun mayReplace(): Boolean

    /** A name no store went aside under yet. */
    fun asideName(appId: String): String

    /** Moves the store aside as [name], unless it is there already, and leaves Bitkit's own files to the next one. */
    suspend fun setAside(name: String)

    /** The newest backup of [identity]'s store, or null when there is none. Throws while that can't be found out. */
    suspend fun backup(identity: ByteArray): PaykitStoreCopy?

    /** Whether [copy] is the one this phone stored last, or restored since, and no other phone goes on with the app. */
    fun isOwn(copy: PaykitStoreCopy): Boolean

    /** Warns of the payments whose end the replaced store alone may have known. */
    suspend fun keepUnfinished()
}

/**
 * Opens an installed app, and gives it another store once Paykit can never open the one it has. The store it had is
 * kept, as nothing tells whether a later version could read it.
 */
class PaykitStoreReplacement<W>(
    private val steps: PaykitStoreReplacementSteps<W>,
    private val stateStore: PaykitEnrollmentStateStore,
    private val restore: PaykitStoreRestore<W>,
) {
    companion object {
        private const val TAG = "PaykitStoreReplacement"

        /** Whether [error] says that the store itself is unreadable. Any other failure can pass by itself. */
        fun isUnreadable(error: Throwable): Boolean =
            error is WalletException.Storage && error.failure is StorageException.Corrupt
    }

    /**
     * Opens the app of [state] from its store. Once Paykit found that unreadable twice in a row, the app goes on from
     * its backup: the one [back] that the user asked for, else the one this phone stored last. Null when it has none
     * Paykit can use, so the identity needs a new app. Throws [PaykitOnOtherPhone] when another phone goes on with the
     * app, and whatever kept the store closed or its backup out of reach, which changes nothing. A store that breaks
     * again in the same start of the app stays closed until the next.
     */
    suspend fun open(state: PaykitEnrollmentState, back: PaykitTakenBack? = null): W? {
        val appId = state.appId ?: return null
        if (state.refusedStore == null) load(state, appId.fromHex())?.let { return it }
        // Named before it moves, so a start cut short goes on with the same one.
        val refused = state.takeIf { it.refusedStore != null }
            ?: steps.asideName(appId).let { name -> stateStore.change(state) { it.refused(name) } }
        steps.setAside(checkNotNull(refused.refusedStore))
        val copy = back?.takeIf { it.isOf(refused) }?.copy ?: ownCopy(refused) ?: return null
        return restore.replace(refused, copy, steps::keepUnfinished)
    }

    /** Null once the store is found unreadable for good. */
    private suspend fun load(state: PaykitEnrollmentState, appId: ByteArray): W? {
        val wallet = runSuspendCatching { steps.load(appId) }.getOrElse { first ->
            if (!isUnreadable(first)) throw first
            // Only what was read of the file may be damaged, not the file.
            steps.closeDatabase()
            runSuspendCatching { steps.load(appId) }.getOrElse {
                if (!isUnreadable(it) || !steps.mayReplace()) throw it
                Logger.error("Replacing the Paykit store, which can't be read: '${describe(it)}'", context = TAG)
                return null
            }
        }
        if (state.isReplacement) endReplacement(state)
        return wallet
    }

    // After a failure the next open tries again.
    private suspend fun endReplacement(state: PaykitEnrollmentState) = withContext(NonCancellable) {
        runSuspendCatching {
            steps.keepUnfinished()
            stateStore.change(state) { it.openedAgain() }
        }.onFailure { Logger.warn("Failed to keep that the Paykit store opened again", it, context = TAG) }
    }

    /** Null without a backup of the app. */
    private suspend fun ownCopy(state: PaykitEnrollmentState): PaykitStoreCopy? {
        val identity = requireNotNull(state.identity?.let(PubkyPublicKeyFormat::toBytes)) { "Invalid Pubky public key" }
        val copy = steps.backup(identity)?.takeIf { it.appId.toHex() == state.appId } ?: return null
        if (!steps.isOwn(copy)) throw PaykitOnOtherPhone()
        return copy
    }
}

/** The app's store is unreadable here, and its newest backup is another phone's, which goes on with the app. */
class PaykitOnOtherPhone : AppError("Another phone goes on with the Paykit app")
