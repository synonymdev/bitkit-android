package to.bitkit.services.paykit

import com.synonym.paykit.AccountEvent
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.WalletEventData
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletHost
import com.synonym.paykit.WalletReceiveReport
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitStoreCopy
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.services.paykit.PaykitWalletService.Companion.describe
import to.bitkit.services.paykit.PaykitWalletService.Companion.isRemoved
import to.bitkit.utils.Logger

/** The calls of Paykit's `WalletHost` and `NativeWallet` that a restore makes, so it runs against fakes. */
interface PaykitStoreRestoreSteps<W> {
    suspend fun restore(copy: PaykitStoreCopy): W

    /**
     * Reads the feed: whether the app was removed from the identity, or left it, also when an earlier read brought
     * that. Null when it can't tell yet, as the feed has more to read or the server asked to wait.
     */
    suspend fun isRemoved(wallet: W): Boolean?

    suspend fun close(wallet: W)
}

class PaykitSdkStoreRestoreSteps(
    private val host: WalletHost,
    /** Whether the server may be asked now, as one that refused a read can have asked to wait. */
    private val mayRead: () -> Boolean,
    /** Told why the first read of a restored store failed. */
    private val onFailed: (Throwable) -> Unit,
    private val onRestored: (PaykitStoreCopy) -> Unit,
    private val onRead: suspend (NativeWallet, WalletReceiveReport) -> Unit,
) : PaykitStoreRestoreSteps<NativeWallet> {
    override suspend fun restore(copy: PaykitStoreCopy) = host.restore(copy.appId, copy.data).also { onRestored(copy) }

    override suspend fun isRemoved(wallet: NativeWallet): Boolean? {
        if (!mayRead()) return null
        return runSuspendCatching { wallet.isAppRemoved(onRead) }.onFailure(onFailed).getOrThrow()
    }

    override suspend fun close(wallet: NativeWallet) = wallet.shutdown()
}

private const val LEFT = "left"

// As a wake, it reads a few pages at most.
private const val FIRST_READS = 5

internal suspend fun NativeWallet.isAppRemoved(
    onRead: suspend (NativeWallet, WalletReceiveReport) -> Unit,
): Boolean? {
    try {
        repeat(FIRST_READS) {
            val report = receive()
            // Paykit tells of a removal by an event too, but only its refusal proves one.
            if (report.events.any { (it.data as? WalletEventData.Account)?.event is AccountEvent.Left }) return true
            // It may have brought a new receive key, which no later read reports.
            onRead(this, report)
            if (report.stopped) return null
            if (!report.more) return false
        }
        return null
    } catch (e: WalletException.Recovery) {
        if (e.failure.code() != LEFT) throw e
        return true
    } catch (e: WalletException.NeedsUser) {
        if (!isRemoved(e)) throw e
        return true
    }
}

/** The backup [copy] another phone made of the app of [identity], which this phone goes on from. */
class PaykitTakenBack(private val identity: String, val copy: PaykitStoreCopy) {
    fun isOf(state: PaykitEnrollmentState): Boolean = state.isFor(identity) && state.appId == copy.appId.toHex()
}

/**
 * Opens an identity's Paykit app from the backup of its store where a new one would be enrolled, as on a restored
 * wallet: with its App ID, its approval, requests, payments and Allowances.
 */
class PaykitStoreRestore<W>(
    private val steps: PaykitStoreRestoreSteps<W>,
    private val stateStore: PaykitEnrollmentStateStore,
    /** Deletes the store of a restored app that was removed, whose marker still names it. */
    private val deleteStore: suspend (PaykitEnrollmentState) -> Unit,
    private val load: suspend (identity: ByteArray) -> PaykitStoreCopy?,
    /** The ID of the signer the app was approved with, null when there is none for Bitkit to bring back. */
    private val signerId: (identity: ByteArray) -> ByteArray?,
) {
    companion object {
        private const val TAG = "PaykitStoreRestore"
        private const val UNUSABLE_CODE = "backup_unusable"

        // Paykit checks the backup's bytes before it writes or asks anyone, so each of these is of the bytes: no later
        // try with them ends otherwise. A store or runtime that failed says nothing of them.
        private fun isUnusable(error: Throwable): Boolean = when (error) {
            is WalletException.NeedsUser -> error.failure.code() == UNUSABLE_CODE
            is WalletException.InvalidInput, is WalletException.NotSent, is WalletException.Recovery -> true
            else -> false
        }
    }

    /**
     * The wallet of [identity]'s app, or null when there is no backup Paykit can use, so the identity enrolls. Throws
     * while that can't be found out: the wallet stays closed, and the next open tries again.
     */
    suspend fun restore(identity: String): W? {
        val publicKey = requireNotNull(PubkyPublicKeyFormat.toBytes(identity)) { "Invalid Pubky public key" }
        val copy = load(publicKey) ?: return null
        val missingSignerId = signerId(publicKey)
        val wallet = restoreUnlessUnusable(copy) ?: return null
        // Marked before the first read, so a kill from here on opens this app and never restores over it.
        closeUnlessDone(wallet, steps::close) {
            val restored = PaykitEnrollmentState.fresh(identity).restored(copy.appId, missingSignerId)
            // That the app opens doesn't show that this installation signs.
            stateStore.saveNew { if (stateStore.hasOtherSigner(identity)) restored.signedElsewhere() else restored }
        }
        Logger.info("Restored the Paykit store from its backup", context = TAG)
        return wallet
    }

    private suspend fun restoreUnlessUnusable(copy: PaykitStoreCopy): W? =
        runSuspendCatching { steps.restore(copy) }.getOrElse {
            if (!isUnusable(it)) throw it
            Logger.warn("Skipped a Paykit store backup that can't be used: '${describe(it)}'", context = TAG)
            null
        }

    /**
     * Goes on with the app of [state] here after another phone did: opens it from that phone's backup [back], over the
     * store it has here, which keeps what only this phone holds. Null for the backup of another identity or app.
     */
    suspend fun takeBack(state: PaykitEnrollmentState, back: PaykitTakenBack): W? {
        if (!back.isOf(state)) return null
        val copy = back.copy
        val identity = requireNotNull(state.identity?.let(PubkyPublicKeyFormat::toBytes)) { "Invalid Pubky public key" }
        val missingSignerId = signerId(identity)
        // Marked before, so a kill right after the restore still brings back the signer, which is the other phone's.
        stateStore.change(state) { it.restored(copy.appId, missingSignerId) }
        val wallet = runCatching { steps.restore(copy) }.getOrElse {
            // The app opens as before, so nothing is owed the first read after a restore.
            withContext(NonCancellable) { runSuspendCatching { putBack(state) } }
                .onFailure { e -> Logger.error("Failed to put the Paykit enrollment back", e, context = TAG) }
            throw it
        }
        Logger.info("Took the Paykit store back from its backup", context = TAG)
        return wallet
    }

    // Also where the app was removed meanwhile, which it stays.
    private suspend fun putBack(state: PaykitEnrollmentState) = stateStore.update { saved ->
        saved.takeIf { it.reference == state.reference }?.notRestored(state)
    }

    /**
     * Opens the app of [state] from its backup [copy], as its store can't be opened any more. Null when Paykit can't
     * use the backup. A start cut short before the marker says that the store was replaced restores it again.
     */
    suspend fun replace(
        state: PaykitEnrollmentState,
        copy: PaykitStoreCopy,
        keepUnfinished: suspend () -> Unit,
    ): W? {
        val identity = requireNotNull(state.identity?.let(PubkyPublicKeyFormat::toBytes)) { "Invalid Pubky public key" }
        val missingSignerId = signerId(identity)
        val wallet = restoreUnlessUnusable(copy) ?: return null
        closeUnlessDone(wallet, steps::close) {
            keepUnfinished()
            stateStore.change(state) { it.replaced().withMissingSigner(missingSignerId) }
        }
        Logger.info("Replaced the Paykit store from its backup", context = TAG)
        return wallet
    }

    /**
     * Whether the app of the opened [wallet] is still there. Only the first read after a restore tells, so an app that
     * hasn't been read since is read here; a removed one is closed, and its store and marker are deleted. A read that
     * fails says nothing, and the next open makes it again.
     */
    suspend fun isStillInstalled(wallet: W): Boolean {
        val state = closeUnlessDone(wallet, steps::close) { stateStore.load() }?.takeIf { it.isRestoredUnread }
            ?: return true
        val isRemoved = closeUnlessDone(wallet, steps::close) {
            runSuspendCatching { steps.isRemoved(wallet) }.getOrElse {
                Logger.warn("Failed to read a restored Paykit app: '${describe(it)}'", context = TAG)
                null
            }
        }
        if (isRemoved == true) {
            Logger.warn("Dropped a restored Paykit app that was removed", context = TAG)
            withContext(NonCancellable) {
                runSuspendCatching { steps.close(wallet) }
                // The marker last: it names whose store it was, and without a store it opens nothing.
                deleteStore(state)
                state.identity?.let { stateStore.drop(it) } ?: stateStore.delete()
            }
            return false
        }
        if (isRemoved == false) closeUnlessDone(wallet, steps::close) { stateStore.change(state) { it.read() } }
        return true
    }
}
