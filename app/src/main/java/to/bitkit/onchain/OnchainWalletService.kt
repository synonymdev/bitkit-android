package to.bitkit.onchain

import android.content.Context
import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.OnchainAddressInfo
import com.synonym.bitkitcore.OnchainAddressType
import com.synonym.bitkitcore.OnchainCoinSelectionAlgorithm
import com.synonym.bitkitcore.OnchainFeeRate
import com.synonym.bitkitcore.OnchainKeychainKind
import com.synonym.bitkitcore.OnchainOutPoint
import com.synonym.bitkitcore.OnchainSyncKind
import com.synonym.bitkitcore.OnchainSyncResult
import com.synonym.bitkitcore.OnchainWallet
import com.synonym.bitkitcore.OnchainWalletAccountConfig
import com.synonym.bitkitcore.OnchainWalletConfig
import com.synonym.bitkitcore.OnchainWalletException
import com.synonym.bitkitcore.OnchainWalletInterface
import com.synonym.bitkitcore.OnchainWalletUtxo
import com.synonym.bitkitcore.onchainGetAddressInfo
import com.synonym.bitkitcore.onchainWalletDeleteStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.WatchOnlyAccountStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.isWipePendingOrUnreadable
import to.bitkit.data.keychain.requireWalletRestoreComplete
import to.bitkit.data.withRequiredNativeSegwitMonitoring
import to.bitkit.di.IoDispatcher
import to.bitkit.env.Env
import to.bitkit.ext.ensureDir
import to.bitkit.ext.nowMs
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.ALL_ADDRESS_TYPES
import to.bitkit.models.DEFAULT_ADDRESS_TYPE
import to.bitkit.models.WATCH_ONLY_ACCOUNT_HIGHEST_PRE_REVEALED_ADDRESS_INDEX
import to.bitkit.models.WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE
import to.bitkit.models.WatchOnlyAccountRecord
import to.bitkit.models.WatchOnlyAccountSetupState
import to.bitkit.models.safe
import to.bitkit.models.toAddressType
import to.bitkit.models.toCoreNetwork
import to.bitkit.models.toSettingsString
import to.bitkit.repositories.OnchainSendAbandonSyncError
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import to.bitkit.utils.ServiceError
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import kotlin.time.TimeSource

/** The calls of bitkit-core that take no wallet object, behind a class so that a test can stand in for them. */
@Singleton
class OnchainWalletCore @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    companion object {
        /** The name bitkit-core gives the store file in its directory. */
        private const val STORE_FILE_NAME = "onchain_wallet.sqlite"

        /** Another wallet's store that stood in the way of this one, see [moveStoreAside]. */
        private const val MOVED_STORE_FILE_NAME = "onchain_wallet.other.sqlite"

        /** What SQLite adds to a store's name for its rollback journal. */
        private const val JOURNAL_SUFFIX = "-journal"
    }

    /**
     * The directory of the wallet store. Only one open wallet may use it at a time. It is under the no-backup
     * directory because Android copies other app files to a new phone, where the store would be out of date.
     */
    fun storagePath(walletIndex: Int): String =
        File(context.noBackupFilesDir, "onchain/${Env.network.name.lowercase()}/wallet$walletIndex").ensureDir().path

    /** False for a missing or empty file. bitkit-core opens both as a new wallet, without an error. */
    fun storeExists(storagePath: String): Boolean = File(storagePath, STORE_FILE_NAME).length() > 0

    suspend fun open(
        mnemonic: String,
        passphrase: String?,
        config: OnchainWalletConfig,
        electrumUrl: String,
        storagePath: String,
    ): OnchainWalletInterface = OnchainWallet.open(
        mnemonic = mnemonic,
        passphrase = passphrase,
        network = Env.network.toCoreNetwork(),
        config = config,
        electrumUrl = electrumUrl,
        storagePath = storagePath,
    )

    suspend fun deleteStore(storagePath: String) = onchainWalletDeleteStore(storagePath)

    /**
     * Renames the store and its journal, in the place of the ones that were moved before. Does nothing without a
     * store. The journal goes first: one that stayed could be taken for the next store's. When the app dies between
     * the two renames, the next call finds a moved journal without a moved store, which is this store's, and keeps it.
     */
    fun moveStoreAside(storagePath: String) {
        val store = File(storagePath, STORE_FILE_NAME)
        if (!store.exists()) return
        val moved = File(storagePath, MOVED_STORE_FILE_NAME)
        if (moved.exists()) deleteMovedStore(storagePath)
        val journal = File(store.path + JOURNAL_SUFFIX)
        if (journal.exists()) rename(journal, File(moved.path + JOURNAL_SUFFIX))
        rename(store, moved)
    }

    /** Deletes the store that [moveStoreAside] moved, if any. */
    fun deleteMovedStore(storagePath: String) {
        val moved = File(storagePath, MOVED_STORE_FILE_NAME)
        // The journal first, so that none is left alone and taken for another store's
        Files.deleteIfExists(File(moved.path + JOURNAL_SUFFIX).toPath())
        Files.deleteIfExists(moved.toPath())
    }

    /**
     * Deletes a moved journal that has no moved store. Its store stayed behind when the app died between the two
     * renames, and that store is gone or about to be deleted: later the journal could be taken for another store's.
     */
    fun deleteStrayMovedJournal(storagePath: String) {
        val moved = File(storagePath, MOVED_STORE_FILE_NAME)
        if (!moved.exists()) Files.deleteIfExists(File(moved.path + JOURNAL_SUFFIX).toPath())
    }

    private fun rename(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    suspend fun addressBalanceSats(address: String, electrumUrl: String): ULong =
        onchainGetAddressInfo(address, electrumUrl, Env.network.toCoreNetwork()).balance
}

sealed class OnchainWalletOpenError(message: String, cause: Throwable) : AppError(message, cause) {
    /**
     * The store was written with another seed or for another network. It is left as it is, and
     * [OnchainWalletService.moveStoreAside] makes room for this wallet's.
     */
    class StoreOfAnotherWallet(cause: Throwable) : OnchainWalletOpenError("Store belongs to another wallet", cause)

    /** The store was written by a newer version of the app. It is left as it is. */
    class AppUpdateRequired(cause: Throwable) : OnchainWalletOpenError("Store needs a newer app version", cause)

    /** The store stayed in use after the wallets this service knows of were stopped. */
    class StoreInUse(cause: Throwable) : OnchainWalletOpenError("Store is in use by another wallet", cause)
}

class OnchainWalletNotOpen : AppError("On-chain wallet is not open")

/**
 * The seed was used before this store existed, or a store of it was lost, and the wallet has not looked everywhere
 * since. Asked for an address: no full scan has covered the account, and its next address could be one that was handed
 * out, or paid, before. Asked for a send: the wallet's coins were never complete, see
 * [OnchainWalletFloors.completeOnce]. [OnchainWalletService.runOwedScan] runs the scan.
 *
 * Also when no scan is owed and only one sync is, for an address: see [OnchainWalletFloors.syncOwed].
 */
class OnchainWalletScanOwed : AppError("On-chain wallet has not looked for its earlier payments yet")

/**
 * The addresses kept for contacts could not be read, so the next address could be one of them. Asked for an address
 * only: the balance, sends and the scan go on.
 */
class OnchainReservedIndexesUnreadable(cause: Throwable) :
    AppError("The addresses reserved for contacts cannot be read", cause)

/** A full scan runs, which can take minutes, and a sync would wait for its end. */
class OnchainScanRunning : AppError("A full scan of the on-chain wallet is running")

class OnchainRevealLimitError : AppError("Reveal index is out of reach")

/** A watch-only account the wallet was opened without, by the id of its record. */
data class OnchainAccountLoadFailure(val recordId: String, val error: Throwable)

/**
 * @property replacedCorruptStore The store could not be read and was replaced by a new one.
 * @property owedScanStopGap Not null while a loaded account owes a full scan, see [OnchainWalletScanOwed].
 * @property importPending True while what ldk-node handed out of a loaded account was not read.
 * @property failedAccounts The watch-only accounts that did not load. The wallet is open without them.
 * @property accountStoreError Why the watch-only accounts could not be read. The wallet is open without any of them.
 */
data class OnchainWalletOpenResult(
    val replacedCorruptStore: Boolean = false,
    val owedScanStopGap: UInt? = null,
    val importPending: Boolean = false,
    val failedAccounts: List<OnchainAccountLoadFailure> = emptyList(),
    val accountStoreError: Throwable? = null,
)

/**
 * How far the open wallet has looked for its payments.
 *
 * @property syncedOnce One sync succeeded, so the balance is the wallet's own.
 * @property completeOnce The wallet's coins were complete once, so it sends. An account added later changes nothing.
 * @property scanOwed A loaded account owes a full scan, or the types that are off wait to be loaded for theirs.
 * @property importOwed What ldk-node handed out of a loaded account was not read yet.
 * @property syncOwed The floor of a loaded account rose, and it hands out no address until the next sync.
 * @property isAddressUndecided The primary account waits for the index of a restored backup to be decided.
 * @property handsOutBeforeScan The primary account owes a scan and may hand out an address all the same.
 * @property isRestored The wallet was restored on this phone or imported from the React Native app.
 */
data class OnchainWalletFacts(
    val syncedOnce: Boolean,
    val completeOnce: Boolean,
    val scanOwed: Boolean,
    val importOwed: Boolean,
    val syncOwed: Boolean,
    val isAddressUndecided: Boolean = false,
    val handsOutBeforeScan: Boolean = false,
    val isRestored: Boolean = false,
)

/**
 * The on-chain wallet of bitkit-core. It owns the one open wallet object and nothing else holds it.
 *
 * Wallet calls are not queued: bitkit-core runs them side by side and lets balance, address and quote calls through
 * while a sync is on the network. The two places that do take turns say why.
 *
 * A store that was lost is replaced by a new one, revealed up to the floors of [OnchainRevealFloorStore]. The lost
 * store may have known payments above a floor, because a sync reveals up to each payment it finds. So the new store
 * hands out no address until a full scan has succeeded, and the mark that says so is kept outside the store.
 *
 * A seed that was used before may have been run by ldk-node, which handed out addresses this store knows nothing of.
 * The indexes ldk-node revealed are read from VSS into the floors, see [importLdkIndexes]. On a wallet that was updated
 * in place an account with such an index hands out the next address at once. On one that was restored a main account
 * hands out the next [ONCHAIN_EARLY_ADDRESSES] after the first sync that began behind the import. Every other account
 * waits for its scan, and the scan stays owed for all of them.
 *
 * Addresses can be reserved for contacts that this store never handed out, see [OnchainReservedIndexes]. Their indexes
 * become floors by themselves, see [applyReservedIndexes], so that no caller of [newAddress] gets one.
 *
 * A restored backup tells how far this app handed out addresses, see [OnchainWalletFloors.backupIndexes]. Such an index
 * becomes a floor when it is plausible, and until that is known its account hands out no address.
 */
@OptIn(ExperimentalTime::class)
@Singleton
@Suppress("TooManyFunctions")
class OnchainWalletService @Inject constructor(
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val keychain: Keychain,
    private val settingsStore: SettingsStore,
    private val watchOnlyAccountStore: WatchOnlyAccountStore,
    private val floorStore: OnchainRevealFloorStore,
    private val createdMark: OnchainCreatedMark,
    private val core: OnchainWalletCore,
    private val ldkIndexReader: OnchainLdkIndexReader,
    private val reservedIndexes: OnchainReservedIndexes,
    private val pump: OnchainEventPump,
    private val clock: Clock,
) : OnchainBackend {
    companion object {
        private const val TAG = "OnchainWalletService"

        /** One open, and one more after each of: a deleted corrupt store, a store in use, accounts left out. */
        private const val MAX_OPEN_ATTEMPTS = 4

        /**
         * The widest scan bitkit-core runs, required after every loss: of the store, which knew payments above the
         * floors because a sync reveals in the store alone, or of the record with the floors.
         */
        private const val WIDEST_STOP_GAP = ONCHAIN_RECOVERY_STOP_GAP

        private const val WALLET_TAG_BYTES = 16

        /**
         * How far above the floor, or above the highest paid address, the receive index of a restored backup may be:
         * as far as the widest scan looks for a payment.
         */
        private const val BACKUP_INDEX_REACH = ONCHAIN_RECOVERY_STOP_GAP

        /** How many unpaid receive addresses in a row the look for the highest paid one passes over. */
        private const val PAID_INDEX_REACH = ONCHAIN_RECOVERY_STOP_GAP
        private const val PAID_INDEX_BATCH = 100u

        /** How many syncs after the scan may leave the receive index of a restored backup undecided. */
        private const val BACKUP_INDEX_SYNCS = 3

        /** The highest index [revealReceiveAddresses] takes. bitkit-core scans at most this many per account. */
        private const val MAX_REVEAL_INDEX = 100_000u
        private const val SEED_MARK_SALT_BYTES = 16

        /**
         * How long a create, a restore and a wipe wait for a turn, as long as a wipe waits for the other two. Who holds
         * one opens, reveals, stops or applies one batch of events: syncs, scans and imports use the network outside.
         */
        val TURN_LIMIT = 30.seconds

        /** How long the import waits for the VSS server. */
        val LDK_IMPORT_TIMEOUT = 30.seconds

        /** How long a sync waits for the import. */
        val LDK_IMPORT_GRACE = 3.seconds

        /**
         * How long a sync leaves the import alone after it failed, so that a VSS server that is down or slow is not
         * asked at every sync.
         */
        val IMPORT_RETRY_INTERVAL = 60.seconds

        /** How often a sync looks again behind payments it found, before a restored wallet waits for its scan. */
        private const val MAX_FOLLOW_UP_SYNCS = 10

        /** A watch-only account with fewer revealed addresses than this above its highest paid one gets more. */
        private const val WATCH_ONLY_LOOK_AHEAD_LEFT = 500u

        /**
         * How far released versions revealed a watch-only account in advance. Its floor when ldk-node's index for it
         * cannot be had.
         */
        private val WATCH_ONLY_PRE_REVEAL = WATCH_ONLY_ACCOUNT_HIGHEST_PRE_REVEALED_ADDRESS_INDEX.toUInt()
    }

    // Opening, stopping, wiping, handing out an address and writing a floor take turns.
    // A store may have one open wallet only, and an open beside a stop or another open could leave two, or delete a
    // store that a wallet still writes to. An address is handed out together with its floor, and a store is replaced
    // together with the mark that a scan is owed, so neither can fall between the two halves of the other.
    // None of these calls waits for the network.
    // The wallet's events are applied in this turn too, so that none is applied for a wallet that is being stopped or
    // wiped, and the pump's own turn is only ever taken inside this one.
    private val storeTurn = Mutex()

    // Held by the caller that takes the look for unlisted activities. Another caller does not wait for it.
    private val unlistedLook = Mutex()

    // A server change is "set, sync, set back on failure". Two at once could each set the other's server back and
    // leave the wallet on a server the settings do not name.
    private val serverChange = Mutex()

    @Volatile
    private var opened: OpenedWallet? = null

    // Told when an account comes to owe a sync, see [setSyncOwedHandler]
    @Volatile
    private var onSyncOwed: () -> Unit = {}

    // See [setSyncHandler]
    @Volatile
    private var syncForCancel: suspend () -> Unit = { sync() }

    // Told when an account stops handing out addresses for now, see [setFactsHandler]
    @Volatile
    private var onFactsChanged: () -> Unit = {}

    // The wallets whose node started in this run of the app. The record says it too, and a write of it can fail
    private val nodesStarted = ConcurrentHashMap.newKeySet<Int>()

    private val _drains = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Emits when a drain has ended, also one that failed: the wallet's records can have changed with it. */
    val drains: SharedFlow<Unit> = _drains.asSharedFlow()

    /** The index of the wallet that is open, or null. */
    val openWalletIndex: Int? get() = opened?.walletIndex

    // Syncs, the owed scan and the import run here and not in the caller, so that they outlive a caller that gives up:
    // bitkit-core finishes a call it began, and what it was for is written down. A stop ends the scan.
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    private val cpfpLinksTurn = Mutex()
    private val send = OnchainCoreSend(scope, clock) { pump.storedTransaction(it) }

    // Guarded by storeTurn
    private val unstopped = mutableListOf<OnchainWalletInterface>()

    // Mixed into the mark of each open's seed, so that the mark says nothing outside this process
    private val seedMarkSalt = ByteArray(SEED_MARK_SALT_BYTES).also { SecureRandom().nextBytes(it) }

    /**
     * Opens the wallet of [walletIndex] from its store, without a network call, after stopping the one that is open.
     *
     * A corrupt store is replaced. No other failure deletes a store. Watch-only accounts that do not load are left
     * out and reported, so that they cannot keep the wallet closed. A store of another seed or network is an error
     * and stays where it is.
     *
     * What the wallet owes is found out here and not told by the caller:
     *
     * - A record that an earlier open of this seed wrote says what is owed.
     * - Without one, a seed with a matching [OnchainCreatedMark] is new and owes nothing.
     * - Every other seed was used before, here or on another phone: it was restored, ldk-node ran it, or its record
     *   was lost. It owes the import and a full scan with the widest stop gap, for good until a wipe.
     *
     * The mark goes before the wallet is handed over, so before the first address can leave.
     */
    suspend fun open(walletIndex: Int): OnchainWalletOpenResult {
        val (result, open) = storeTurn.withLock { openLocked(walletIndex) to opened }
        // What an earlier process read from the server and did not get to apply. The wallet is open by now, so
        // nothing is thrown from here on, not even the caller's cancellation: a caller that got an error would not
        // know of a wallet it has to stop. A cancelled caller finds out at its next step.
        try {
            open?.let { drain(it) }
        } catch (_: CancellationException) {
            Logger.debug("Open was cancelled while it applied on-chain events", context = TAG)
        }
        return result
    }

    /** Stops the open wallet, if any. After it every wallet call fails until [open]. */
    suspend fun stop() = withContext(NonCancellable) {
        storeTurn.withLock { stopLocked() }.getOrThrow()
    }

    /** [stop] before the seed of a new wallet is stored. Throws when the turn does not come in [TURN_LIMIT]. */
    suspend fun stopForSeed() = storeTurn.withTurn(TURN_LIMIT) { stopLocked().getOrThrow() }

    /**
     * Stops the wallet of [walletIndex] if it is open, then deletes its created mark, its stores and its floors. Each
     * turn is waited for no longer than [TURN_LIMIT], and nothing is deleted when one does not come.
     */
    suspend fun wipe(walletIndex: Int) = wipe(walletIndex, recordAfter = null, limit = TURN_LIMIT)

    /**
     * [wipe] before the seed of a wallet the user had elsewhere is stored. The empty record it leaves keeps that wallet
     * from passing for one of this app that was only updated, and notes it as [OnchainWalletFloors.restored].
     * [isRestored] says that the user entered its words. Without it they come from the React Native app, and the turns
     * are waited for without a limit: that import is not tried again after an error.
     */
    suspend fun wipeForSeed(walletIndex: Int, isRestored: Boolean) = wipe(
        walletIndex = walletIndex,
        recordAfter = OnchainWalletFloors(restored = true),
        limit = TURN_LIMIT.takeIf { isRestored },
    )

    /**
     * To be called before ldk-node starts: from then on it stores indexes of its own, which say nothing about what a
     * restored wallet handed out before. An import that is owed gets a short time to end first, and what was imported
     * until then stands. When the record cannot be written this throws, the node counts as started in this run all the
     * same, and the next write of the record says so.
     */
    suspend fun nodeStarts(walletIndex: Int) {
        val isWaiting = runSuspendCatching { floorStore.load(walletIndex)?.run { restored && !nodeStarted } }
            .getOrNull() ?: false
        if (isWaiting) opened?.takeIf { it.walletIndex == walletIndex }?.let { importDuringSync(it) }
        nodesStarted += walletIndex
        withContext(NonCancellable) { floorStore.update(walletIndex) { it?.withNodeStarted() } }
    }

    private fun OnchainWalletFloors.withNodeOf(open: OpenedWallet): OnchainWalletFloors =
        if (open.walletIndex in nodesStarted) withNodeStarted() else this

    private suspend fun wipe(walletIndex: Int, recordAfter: OnchainWalletFloors?, limit: Duration?) {
        storeTurn.withTurn(limit) {
            // Before anything is deleted: with floors that cannot be read now, the store would go and its record stay
            floorStore.load(walletIndex)
            // A new store numbers its events from the start, so a failure counted for the old one could be taken for
            // an event of the new one. Also before anything is deleted, as it waits for the pump's turn. The old store
            // counts no further one: that takes the store turn.
            pump.forgetFailures(walletIndex, limit)
            if (opened?.walletIndex == walletIndex) stopLocked().getOrThrow()
            // A wallet whose stop failed may still hold the store, which then could never be deleted
            stopUnstopped()
            withContext(ioDispatcher) { createdMark.delete(walletIndex) }
            core.deleteStore(core.storagePath(walletIndex))
            // It has the public keys and the history of another wallet the user had here
            withContext(ioDispatcher) { core.deleteMovedStore(core.storagePath(walletIndex)) }
            nodesStarted -= walletIndex
            floorStore.update(walletIndex) { recordAfter }
        }
        Logger.info("Wiped on-chain wallet '$walletIndex'", context = TAG)
    }

    /**
     * For [OnchainWalletOpenError.StoreOfAnotherWallet]: renames the store that is in the way, so that the next [open]
     * makes one for the seed the user has. Nothing of it is lost: it stays until a wipe, or until another one is
     * moved. The next open finds the store gone and decides what the wallet owes, so this writes no record.
     */
    suspend fun moveStoreAside(walletIndex: Int) = withContext(NonCancellable) {
        storeTurn.withLock {
            if (opened?.walletIndex == walletIndex) stopLocked().getOrThrow()
            stopUnstopped()
            withContext(ioDispatcher) { core.moveStoreAside(core.storagePath(walletIndex)) }
            // The store that replaces it numbers its events from the start
            pump.forgetFailures(walletIndex)
        }
        Logger.error("Moved the on-chain store of another wallet aside for wallet '$walletIndex'", context = TAG)
    }

    /** What the rest of the app does when the wallet's transactions change. See [OnchainEventEffects]. */
    fun setEventEffects(effects: OnchainEventEffects) = pump.setEffects(effects)

    /**
     * [handler] runs each time the floor of an account rose to a known index, so that the account hands out no address
     * before the next sync. It is called in the store turn: it returns at once and calls nothing here.
     */
    fun setSyncOwedHandler(handler: () -> Unit) {
        onSyncOwed = handler
    }

    /**
     * [handler] is the sync this wallet asks for itself before a cancel. It syncs or joins the sync that runs, throws
     * what [sync] throws, and tells the rest of the app of the round. Without one the wallet syncs by itself.
     */
    fun setSyncHandler(handler: suspend () -> Unit) {
        syncForCancel = handler
    }

    /**
     * [handler] runs when [facts] changed in between: an account handed out the last address it may before its scan,
     * or a sync has to be repeated before the next address. It is called in the store turn: it returns at once and
     * calls nothing here.
     */
    fun setFactsHandler(handler: () -> Unit) {
        onFactsChanged = handler
    }

    /**
     * Marks the incoming payments of [txids] as transfers from Spending. For when Spark's list of withdrawals loads
     * or changes: the event of a withdrawal can be applied before Spark has told it.
     */
    suspend fun markSparkWithdrawals(txids: Collection<String>) = pump.markSparkWithdrawals(txids)

    /**
     * Applies the events the wallet's store holds to the activities, without a network call. Every sync and scan does
     * this already; this is for a caller that needs the activities of a transaction it just sent. Throws when an
     * event could not be applied yet, see [OnchainEventPump.drain].
     */
    suspend fun drainEvents(): OnchainEventDrainResult {
        val open = requireOpen()
        return drain(open).getOrThrow()
    }

    /**
     * Brings the store up to date with the Electrum server. A call made while a sync runs joins it.
     *
     * In this order: accounts whose reveal failed are revealed again; the import of ldk-node's indexes is tried while
     * it is owed, and waited for [LDK_IMPORT_GRACE] at most, so that the sync covers what it reveals and a wallet
     * without the VSS server still shows its balance; bitkit-core's sync; what it says about the wallet; the events.
     * A failed import does not fail the sync, and goes on after it when it takes longer.
     *
     * It runs no scan, see [runOwedScan], and waits for none: it throws [OnchainScanRunning] at once while one runs.
     * A caller that gives up ends its wait and not the sync.
     */
    suspend fun sync() {
        val open = requireOpen()
        if (!open.calls.beginSync()) throw OnchainScanRunning()
        val syncing = scope.async {
            val synced = try {
                importDuringSync(open)
                syncUntilStill(open)
            } finally {
                open.calls.endSync()
            }
            // Also after a sync that failed: it may have stored events before it did, and earlier ones may be left
            drain(open)
            if (synced.getOrNull()?.joined == false) countBackupIndexSync(open)
            synced
        }
        syncing.await().getOrThrow()
        hideUnlistedOnce(open)
    }

    /**
     * Runs the full scan a loaded account owes, with the gap the wallet requires. True when a scan ran to its end,
     * false when none is owed or a sync, a scan, a server change or the import is running: what the import finds
     * can widen the scan that is owed. A scan that fails is thrown and stays owed. An
     * account that was loaded, or a watch-only one that was revealed, while the scan ran still owes one afterwards.
     *
     * The first one also covers the address types that are off and were used, see [typeLook].
     *
     * A caller that gives up ends its wait and not the scan. A stop, a wipe and a server change end it.
     */
    suspend fun runOwedScan(): Boolean {
        val open = requireOpen()
        val look = runSuspendCatching { startTypeLook(open) }.onFailure {
            Logger.warn("Failed to load the address types that are off: ${redacted(it)}", context = TAG)
        }
        val stopGap = owedScanStopGap(open)
        if (stopGap == null) {
            // Nothing else is owed, so the look alone decides whether this is tried again
            val hasEnded = look.getOrThrow()
            if (hasEnded) hideUnlistedOnce(open)
            return hasEnded
        }
        val scanning = scope.async(start = CoroutineStart.LAZY) { runSuspendCatching { scan(open, stopGap) } }
        if (!beginScan(open, scanning)) {
            scanning.cancel()
            return false
        }
        scanning.start()
        val scanned = try {
            scanning.await()
        } catch (_: CancellationException) {
            // This caller gave up, or the wallet was stopped and the scan with it
            currentCoroutineContext().ensureActive()
            throw OnchainWalletNotOpen()
        }
        scanned.getOrThrow()
        hideUnlistedOnce(open)
        return true
    }

    // Loads the address types that are off and may have been used, so that the owed scan covers them. The settings do
    // not name them: until the look ends only this open knows of them, and one the app dies in begins again. One that
    // was scanned before needs only a sync. True when there was none and the look is over.
    private suspend fun startTypeLook(open: OpenedWallet): Boolean {
        if (!record(open).isTypeLookOwed() || open.typeLook?.hasGivenUp == true) return false
        val look = open.typeLook ?: TypeLook(typesToLookAt(open), clock.nowMs())
        if (look.types.isEmpty()) {
            storeTurn.withLock {
                if (opened !== open) throw OnchainWalletNotOpen()
                updateRecord(open) { it.copy(offTypesLooked = true) }
            }
            Logger.info("Looked at no address types", context = TAG)
            return true
        }
        open.typeLook = look
        if (look.isLoaded) return false
        loadForLook(open, look).onFailure {
            look.failures++
            if (look.failures >= MAX_TYPE_LOOK_FAILURES) giveUpTypes(open, look)
        }.getOrThrow()
        look.isLoaded = true
        return false
    }

    // One that fails keeps no other one from being loaded. The first failure is the result.
    private suspend fun loadForLook(open: OpenedWallet, look: TypeLook): Result<Unit> = look.types
        .map { OnchainAccount(it) }
        .filter { it !in open.wallet.loadedAccounts() || it in open.belowFloor }
        .map { account ->
            runSuspendCatching {
                storeTurn.withLock {
                    if (opened !== open) throw OnchainWalletNotOpen()
                    // bitkit-core kept what the scan found, and a sync asks for what came since
                    updateRecord(open) { if (it.isScanOwed(account)) it else it.moved(listOf(account)) }
                }
                loadAccount(account) {
                    if (account !in it.loadedAccounts()) {
                        it.addAddressTypeToMonitor(account.addressType.toOnchainAddressType())
                    }
                }
            }
        }
        .firstOrNull { it.isFailure } ?: Result.success(Unit)

    // A type that cannot be loaded or revealed would owe its scan for ever, and the view of the wallet with it. So it
    // is taken out, and the look is taken at the others alone. It stays owed for the next start: until then no type
    // is turned off and no unlisted activity is hidden.
    private suspend fun giveUpTypes(open: OpenedWallet, look: TypeLook) = withContext(NonCancellable) {
        storeTurn.withLock {
            if (opened !== open) throw OnchainWalletNotOpen()
            val loaded = open.wallet.loadedAccounts()
            val failed = look.types.map { OnchainAccount(it) }.filter { it !in loaded || it in open.belowFloor }
            failed.filter { look.isOnlyLookedAt(it.addressType) }.forEach { account ->
                runSuspendCatching {
                    if (account in loaded) {
                        open.wallet.removeAddressTypeFromMonitor(account.addressType.toOnchainAddressType())
                    }
                    open.belowFloor -= account
                }.onFailure { Logger.warn("Failed to unload an address type: ${redacted(it)}", context = TAG) }
            }
            val types = failed.map { it.addressType }.toSet()
            look.giveUp(types)
            Logger.error(
                "Gave up the look at address types '${types.settingsStrings().joinToString()}' until the next start",
                context = TAG,
            )
        }
    }

    // While the ledger of reserved addresses cannot be read, every type may have had one. Else the look would not start
    // and the wallet would owe its scan for as long.
    private suspend fun typesToLookAt(open: OpenedWallet): Set<AddressType> {
        val config = onchainWalletConfig(settingsStore.data.first())
        val typesOn = (config.addressTypesToMonitor + config.addressType).map { it.toBitkitAddressType() }
        val floors = record(open)
        val reserved = runSuspendCatching { reservedIndexes.highest().keys }.getOrElse {
            Logger.warn("Failed to read the reserved indexes for a look: ${redacted(it)}", context = TAG)
            ALL_ADDRESS_TYPES
        }
        return OnchainLdkIndexImport.mainAccounts
            .filter { it.addressType !in typesOn && (floors.mayBeUsed(it) || it.addressType in reserved) }
            .map { it.addressType }.toSet()
    }

    // Held for the moment of the start only: an import that begins later waits for no scan
    private fun beginScan(open: OpenedWallet, scanning: Job): Boolean {
        if (!open.importTurn.tryLock()) return false
        return try {
            open.calls.beginScan(scanning)
        } finally {
            open.importTurn.unlock()
        }
    }

    // A sync after the first one asks 25 addresses past the last known one and does not go on behind what it finds. So
    // before the scan of a restored wallet it is repeated until it finds nothing new. When that does not end, the
    // addresses wait for the scan. The syncs are over when this returns; one that fails leaves the account owing one.
    private suspend fun syncUntilStill(open: OpenedWallet): Result<OnchainSyncResult> {
        var last = syncCore(open)
        val first = last.result
        repeat(MAX_FOLLOW_UP_SYNCS) {
            if (last.moved.isEmpty()) return first
            last = syncCore(open)
            last.result.onFailure { error ->
                Logger.warn("Failed to look behind the payments found: ${redacted(error)}", context = TAG)
                return first
            }
        }
        val moved = last.moved
        if (moved.isEmpty()) return first
        Logger.warn("Left the addresses of '${moved.size}' accounts to the scan", context = TAG)
        withContext(NonCancellable) {
            storeTurn.withLock {
                if (opened !== open) return@withLock
                updateRecord(open) { moved.fold(it) { floors, account -> floors.unindexed(account) } }
            }
        }
        return first
    }

    // Those of `early` that this sync did not ask to their end, when it found transactions. bitkit-core does not tell
    // how far an account is revealed, but only a new transaction moves that.
    private suspend fun movedBy(
        open: OpenedWallet,
        result: OnchainSyncResult,
        early: List<OnchainAccount>,
        listedBefore: Set<String>?,
    ): Set<OnchainAccount> {
        if (early.isEmpty() || (listedBefore != null && listedTxids(open) == listedBefore)) return emptySet()
        val asWhole = result.syncedAccounts.filter { it.kind == OnchainSyncKind.FULL_SCAN }
            .map { OnchainAccount(it.account.addressType.toBitkitAddressType(), it.account.accountIndex) }
        return early.toSet() - asWhole.toSet()
    }

    // Null when the list cannot be read: then every sync counts as one that found something
    private suspend fun listedTxids(open: OpenedWallet): Set<String>? =
        runSuspendCatching { open.wallet.listTransactions().map { it.txid }.toSet() }.getOrNull()

    // One sync of bitkit-core, and what it says about the wallet: written before the drain, so that a death in the
    // drain does not take it back.
    private suspend fun syncCore(open: OpenedWallet): CoreSync {
        val before = storeTurn.withLock {
            // An account whose reveal failed is tried again first, so that this sync can count for it
            open.belowFloor.toList().forEach { revealToFloor(open, it) }
            val floors = record(open)
            val loaded = open.wallet.loadedAccounts()
            ViewBeforeSync(
                looksComplete = loaded.none { floors.isImportOwed(it) || it in open.belowFloor },
                floorRaises = open.floorRaises,
                atFloor = open.atFloor(loaded),
                early = loaded.filter(floors::isEarly),
            )
        }
        val listed = if (before.early.isEmpty()) null else listedTxids(open)
        open.listedBeforeSync = listed
        val synced = open.listing { runSuspendCatching { open.wallet.sync() } }
        val result = synced.getOrElse {
            open.listedBeforeSync = null
            return CoreSync(synced)
        }
        var moved = emptySet<OnchainAccount>()
        val movedNow = movedBy(open, result, before.early, listed)
        withContext(NonCancellable) {
            storeTurn.withLock {
                open.listedBeforeSync = null
                if (opened !== open) return@withLock
                val isComplete = before.looksComplete && open.floorRaises == before.floorRaises
                val asked = open.stillAtFloor(before.atFloor)
                val floors = record(open)
                moved = movedNow
                val known = floors.synced(asked).moved(moved).reached(result.tipHeight)
                    .copy(syncedOnce = true, completeOnce = floors.completeOnce || isComplete)
                // Most syncs learn nothing new and write nothing
                if (known == floors) return@withLock
                updateRecord(open) {
                    it.synced(asked).moved(moved).reached(result.tipHeight)
                        .copy(syncedOnce = true, completeOnce = known.completeOnce)
                }
                // Told now and not when the repeats are over: a screen that is refused an address meanwhile asks again
                // once the account owes no sync, and has to see that it owed one
                if (moved.isNotEmpty()) onFactsChanged()
            }
        }
        return CoreSync(synced, moved)
    }

    /**
     * Moves the open wallet to another Electrum server and syncs with it. When that sync fails the wallet goes back to
     * the server it had. The caller saves the setting after this returns, so that the next [open] names the server
     * the wallet closed with.
     *
     * A scan that runs is ended by it, at its next request. The address already in use would end nothing, and the
     * sync would wait for the whole scan: then this returns at once.
     */
    suspend fun setElectrumServer(url: String) = serverChange.withLock {
        val open = requireOpen()
        val wallet = open.wallet
        val previousUrl = wallet.status().electrumUrl
        if (!open.calls.beginServerChange(isSameServer = url == previousUrl)) return@withLock
        var isSynced = false
        try {
            // bitkit-core finishes this call whatever happens to the caller, so the caller's cancellation is looked
            // at after it, where the server can be set back
            withContext(NonCancellable) { wallet.setElectrumServer(url) }
            currentCoroutineContext().ensureActive()
            var synced = syncCore(open).result
            // An address type or an account that was loaded meanwhile ends the sync, and says nothing about the server
            if (synced.exceptionOrNull() is OnchainWalletException.SyncSuperseded) synced = syncCore(open).result
            drain(open)
            synced.getOrThrow()
            isSynced = true
        } finally {
            if (!isSynced) {
                withContext(NonCancellable) {
                    runSuspendCatching { wallet.setElectrumServer(previousUrl) }
                        .onFailure { Logger.error("Failed to restore Electrum server: ${redacted(it)}", context = TAG) }
                }
            }
            open.calls.endServerChange()
        }
    }

    /** The server the open wallet asks. */
    suspend fun electrumServer(): String = wallet().status().electrumUrl

    /** The height of the last block the open wallet knows, null before its first sync. */
    suspend fun tipHeight(): UInt? = wallet().status().tipHeight.takeIf { it > 0u }

    /** The transactions the open wallet lists, by txid, with the height of their block, 0 while unconfirmed. */
    suspend fun listedHeights(): Map<String, UInt> = wallet().listTransactions().associate {
        it.txid.lowercase() to (it.confirmationHeight ?: 0u)
    }

    override suspend fun balance(): OnchainBalance = wallet().balance().let {
        OnchainBalance(totalSats = it.totalSats, spendableSats = it.spendableSats)
    }

    override suspend fun balance(account: OnchainAccount): OnchainBalance = wallet()
        .getBalanceForOnchainWalletAccount(account.addressType.toOnchainAddressType(), account.accountIndex)
        .let { OnchainBalance(totalSats = it.totalSats, spendableSats = it.spendableSats) }

    override suspend fun addressBalanceSats(address: String): ULong =
        core.addressBalanceSats(address, wallet().status().electrumUrl)

    override suspend fun watchedReceiveIndexes(): Map<AddressType, UInt> {
        val open = requireOpen()
        val facts = facts()
        if (!facts.syncedOnce || facts.scanOwed || facts.syncOwed) return emptyMap()
        val floors = record(open)
        return open.wallet.listMonitoredAddressTypes().map { it.toBitkitAddressType() }.mapNotNull { type ->
            val account = OnchainAccount(type)
            // One whose reveal failed has addresses below its floor that no sync asks for
            floors.floorOf(account)?.takeIf { account !in open.belowFloor }?.let { type to it }
        }.toMap()
    }

    /**
     * Fails with [OnchainWalletScanOwed] while the account may hand out none, see [OnchainWalletFloors.mayHandOut],
     * and with [OnchainReservedIndexesUnreadable] while the address could be one that is reserved for a contact.
     * Returns no address whose floor is not written.
     *
     * [isForContact] leaves the last address before the scan of a restored wallet to the receive screen.
     */
    override suspend fun newAddress(
        account: OnchainAccount?,
        isForContact: Boolean,
    ): OnchainAddress = storeTurn.withLock {
        val open = requireOpen()
        val needed = if (isForContact) 2u else 1u
        val target = account ?: open.wallet.primaryAccount()
        // Asked each time: another device's reservations can come in at any moment
        applyReservedIndexes(open, listOf(target))
        // Before the reveal, so that one that keeps failing reads as "not yet" and holds back no cancel
        if (!record(open).mayHandOut(target, needed)) throw OnchainWalletScanOwed()
        // Never an address at or below the floor: an account whose reveal failed is tried again first
        if (target in open.belowFloor) revealToFloor(open, target).getOrThrow()
        // Once the store has revealed the address, its floor is written whatever happens to the caller
        withContext(NonCancellable) {
            if (!record(open).mayHandOut(target, needed)) throw OnchainWalletScanOwed()
            val info = open.wallet.newAddressInfoForAccount(
                target.addressType.toOnchainAddressType(),
                target.accountIndex,
            )
            if (isBehindRunningSync(open, target)) {
                updateRecord(open) { it.raise(target, info.index).moved(setOf(target)) }
                onSyncOwed()
                throw OnchainWalletScanOwed()
            }
            updateRecord(open) { it.raise(target, info.index).handedOut(target, 1u) }
            if (!record(open).mayHandOut(target)) onFactsChanged()
            info.toOnchainAddress()
        }
    }

    // bitkit-core moves the account as soon as it has the answer, and the record learns it a moment later. Asked after
    // the address was taken, so that nothing can come in between.
    private suspend fun isBehindRunningSync(open: OpenedWallet, account: OnchainAccount): Boolean {
        val before = open.listedBeforeSync ?: return false
        return record(open).isEarly(account) && listedTxids(open) != before
    }

    override suspend fun addressAt(account: OnchainAccount, keychain: OnchainKeychain, index: UInt): OnchainAddress =
        wallet().addressInfoForAccountAtIndex(
            addressType = account.addressType.toOnchainAddressType(),
            accountIndex = account.accountIndex,
            keychain = keychain.toKeychainKind(),
            index = index,
        ).toOnchainAddress()

    override suspend fun addresses(
        account: OnchainAccount,
        keychain: OnchainKeychain,
        start: UInt,
        count: UInt,
    ): List<OnchainAddress> = wallet().addressInfosForAccount(
        addressType = account.addressType.toOnchainAddressType(),
        accountIndex = account.accountIndex,
        keychain = keychain.toKeychainKind(),
        startIndex = start,
        count = count,
    ).map { it.toOnchainAddress() }

    /**
     * The addresses up to [toIndex] count as handed out, and may have been paid. So a main account hands out no
     * further one until the next sync, and a watch-only account of a wallet that requires a gap owes a scan.
     *
     * A caller reveals addresses to give them to payers. So an index above the floor is refused as [newAddress]
     * refuses: with [OnchainWalletScanOwed] while the account may hand out none. An index at or below the floor hands
     * out nothing new and is taken. Above it [OnchainReservedIndexesUnreadable] is thrown as by [newAddress].
     */
    override suspend fun revealReceiveAddresses(account: OnchainAccount, toIndex: UInt): Unit = storeTurn.withLock {
        val open = requireOpen()
        if (toIndex > MAX_REVEAL_INDEX) throw OnchainRevealLimitError()
        val floors = record(open)
        val floor = floors.floorOf(account)
        if (floor != null && toIndex <= floor) {
            // Nothing new counts as handed out, so nothing is owed. The store is at its floor, or is brought there.
            if (account in open.belowFloor) revealToFloor(open, account).getOrThrow()
            return@withLock
        }
        applyReservedIndexes(open, listOf(account))
        // Read again: the index can be one that is reserved, and then it is a floor by now
        val known = record(open)
        if (known.floorOf(account)?.let { toIndex <= it } == true) {
            revealToFloor(open, account).getOrThrow()
            return@withLock
        }
        val next = known.floorOf(account)?.let { it + 1u } ?: 0u
        val count = toIndex - next + 1u
        if (!known.mayHandOut(account, count)) throw OnchainWalletScanOwed()
        raiseFloor(open, account, toIndex, isLoaded = true) { it.handedOut(account, count) }
    }

    /**
     * Reads from VSS how far ldk-node revealed the receive addresses of each account, and makes those indexes the
     * floors. ldk-node kept that only in VSS, and it handed out addresses the app never saw (for channel closes and
     * refunds), so nothing on the device can stand in for it.
     *
     * It does nothing for a wallet that is new, and nothing once every account was imported, so it can be called at
     * any time. [sync] calls it. Throws when the indexes could not be read; the import then stays pending. No
     * scan starts while it runs, which is a limited time. A failed one holds back no scan, whose end lets the
     * accounts hand out addresses without it. It deletes and writes nothing in VSS.
     *
     * - An account ldk-node has no index for, or no wallet data at all beside accounts that have, revealed nothing.
     * - Account 0 of every address type is asked for each time.
     * - An answer that can never change does not hold the wallet: a store with nothing of ldk-node in it, which is
     *   also what a store of another wallet looks like, an account whose data cannot be decrypted or decoded, and an
     *   index above the highest one [revealReceiveAddresses] takes, which no wallet reaches and which is refused
     *   before it becomes a floor. The wallet then owes the recovery scan, the accounts this is about count as
     *   imported and hand out no address until that scan covered them. A watch-only account gets the floor 999 in
     *   that case, because released versions revealed it that far in advance. The other accounts get their floors.
     * - Only a failure that can pass keeps the import pending: no connection, no answer in time, a rejected login,
     *   a server error.
     *
     * @param reread Reads the accounts that were imported before as well. It is for an app that still runs ldk-node
     * beside this wallet: the node reveals addresses on its own, and each start has to pick up the ones since the last
     * read. An account whose index went up owes a sync, and a watch-only one a scan again.
     */
    suspend fun importLdkIndexes(reread: Boolean = false) {
        val open = requireOpen()
        if (!reread && !record(open).importOwed) return
        open.importTurn.withLock { importPending(open, reread) }
    }

    /** Waits for the import that runs, if one does, and answers whether one did. No scan starts beside it. */
    suspend fun waitForRunningImport(): Boolean {
        val open = opened?.takeIf { it.importTurn.isLocked } ?: return false
        open.importTurn.withLock { }
        return true
    }

    /**
     * Makes the indexes reserved for contacts floors now, after a backup brought them, and not at the next address.
     * One that cannot be read is logged: each new address asks again.
     */
    suspend fun applyReservations() = storeTurn.withLock {
        val open = requireOpen()
        val accounts = open.wallet.loadedAccounts()
        applyReservedIndexesLogged(open, accounts)
        applyBackupIndexes(open)
        accounts.filter { it in open.belowFloor }.forEach { revealToFloor(open, it) }
    }

    /**
     * Keeps the revealed addresses of each watch-only account far enough ahead of its highest paid one. bitkit-core
     * itself looks 20 past the last revealed address, and whoever hands these addresses out can skip more unpaid ones
     * than that; ldk-node looked 1000 ahead. To be called after a sync.
     *
     * The floor rises in steps, and only for an account that had its scan: every index below the new floor is asked
     * for by the next sync, so the raise owes that one and no scan.
     */
    suspend fun extendWatchOnlyLookAhead() {
        val open = requireOpen()
        if (lookAheadAccounts(open).isEmpty()) return
        val paid = paidAddresses(open)
        storeTurn.withLock {
            if (opened !== open) return
            lookAheadAccounts(open).forEach { account ->
                val floor = record(open).floorOf(account)
                val paidIndex = highestPaidIndex(open, account, floor, paid)
                val left = if (floor == null) 0u else floor + 1u - minOf(paidIndex?.plus(1u) ?: 0u, floor + 1u)
                if (left >= WATCH_ONLY_LOOK_AHEAD_LEFT) return@forEach
                val index = minOf((paidIndex ?: 0u) + WATCH_ONLY_PRE_REVEAL, MAX_REVEAL_INDEX)
                if (floor != null && index <= floor) return@forEach
                raiseMainFloor(open, account, index, isLoaded = true)
                revealToFloor(open, account).getOrThrow()
                Logger.info("Revealed '${account.floorKey()}' further, up to '$index'", context = TAG)
            }
        }
    }

    private suspend fun lookAheadAccounts(open: OpenedWallet): List<OnchainAccount> {
        val floors = record(open)
        return open.wallet.loadedAccounts().filter { it.accountIndex > 0u && !floors.isScanOwed(it) }
    }

    // The addresses the wallet's transactions pay. bitkit-core does not tell which addresses were used, so they come
    // from the stored details, each transaction read once while the wallet is open. The turn is not held during the
    // reads, so that no caller waits for those of another one.
    private suspend fun paidAddresses(open: OpenedWallet): Set<String> {
        val listed = open.wallet.listTransactions().map { it.txid }
        val unread = open.lookAheadTurn.withLock { listed.filter { it !in open.readForLookAhead } }
        unread.forEach { txid ->
            val details = pump.storedTransaction(txid) ?: return@forEach
            open.lookAheadTurn.withLock {
                open.readForLookAhead += txid
                open.paidAddresses += details.outputs.mapNotNull { it.address }
            }
        }
        return open.lookAheadTurn.withLock { open.paidAddresses.toSet() }
    }

    /**
     * Records the highest paid receive index of each main account, for the wallet backup. To be called after a sync,
     * with nothing waiting for it: it reads the details of every transaction and derives many addresses. It does
     * neither while the transactions and accounts are those of the last look, also after an app start. A call made
     * while one runs does nothing, and the next sync looks again at what it left out.
     */
    suspend fun recordPaidIndexes() {
        val open = requireOpen()
        if (!open.paidLookTurn.tryLock()) return
        try {
            lookForPaidIndexes(open)
        } finally {
            open.paidLookTurn.unlock()
        }
    }

    private suspend fun lookForPaidIndexes(open: OpenedWallet) {
        val start = TimeSource.Monotonic.markNow()
        val txids = open.wallet.listTransactions().map { it.txid }
        val accounts = open.wallet.loadedAccounts().filter { it.accountIndex == 0u }
        val known = record(open)
        val mark = paidLookMark(accounts, txids)
        if (txids.isEmpty() || mark == known.paidLook) return
        val paid = paidAddresses(open)
        // One without details yet is read after a later sync, so this look does not count as the last one
        val isComplete = open.lookAheadTurn.withLock { open.readForLookAhead.containsAll(txids) }
        val look = paid.size to accounts
        if (!isComplete && look == open.paidLook) return
        val found = accounts.mapNotNull { account ->
            highestPaidReceiveIndex(open, account, known, paid)?.let { account to it }
        }
        storeTurn.withLock {
            if (opened !== open) return
            updateRecord(open) {
                val all = found.fold(it) { floors, (account, index) -> floors.paid(account, index) }
                if (isComplete) all.copy(paidLook = mark) else all
            }
        }
        open.paidLook = look
        Logger.info(
            "Looked for paid receive indexes in '${txids.size}' transactions in " +
                "'${start.elapsedNow().inWholeMilliseconds}' ms",
            context = TAG,
        )
    }

    // Without the floors: each address shown would cost a whole look. So when one transaction pays two addresses, and
    // one is out of reach until a floor rises, that one is found only after the next transaction.
    private fun paidLookMark(accounts: List<OnchainAccount>, txids: List<String>): String =
        MessageDigest.getInstance("SHA-256")
            .digest((accounts.map { it.floorKey() }.sorted() + txids.sorted()).joinToString("\n").encodeToByteArray())
            .toHex()

    // The highest one above the index that is known, or null. Looks PAID_INDEX_REACH past the floor and past each
    // payment it finds.
    private suspend fun highestPaidReceiveIndex(
        open: OpenedWallet,
        account: OnchainAccount,
        known: OnchainWalletFloors,
        paid: Set<String>,
    ): UInt? {
        val start = known.paidIndexOf(account)?.plus(1u) ?: 0u
        val addresses = open.receiveAddresses.getOrPut(account) { mutableListOf() }
        var end = maxOf(start, minOf(known.floorOf(account) ?: 0u, MAX_REVEAL_INDEX)) + PAID_INDEX_REACH
        while (true) {
            deriveReceiveAddresses(open, account, addresses, start..end)
            val highest = addresses.filter { it.address in paid }.maxOfOrNull { it.index }
            if (highest == null || highest < start) return null
            if (highest + PAID_INDEX_REACH <= end) return highest
            end = highest + PAID_INDEX_REACH
        }
    }

    // Continues the [addresses] of an earlier look, so that a payment costs the few that are new. In small parts,
    // because bitkit-core holds the wallet for each call and a send would wait for it.
    private suspend fun deriveReceiveAddresses(
        open: OpenedWallet,
        account: OnchainAccount,
        addresses: MutableList<OnchainAddressInfo>,
        range: UIntRange,
    ) {
        var next = addresses.lastOrNull()?.index?.plus(1u) ?: range.first
        while (next <= range.last) {
            val count = minOf(PAID_INDEX_BATCH, range.last - next + 1u)
            addresses += open.wallet.addressInfosForAccount(
                addressType = account.addressType.toOnchainAddressType(),
                accountIndex = account.accountIndex,
                keychain = OnchainKeychainKind.EXTERNAL,
                startIndex = next,
                count = count,
            )
            next += count
        }
    }

    private suspend fun isEveryPaymentRead(open: OpenedWallet): Boolean = open.lookAheadTurn.withLock {
        open.wallet.listTransactions().all { it.txid in open.readForLookAhead }
    }

    // Looks only where a paid address would call for a raise: at the last addresses up to the floor, and past it as
    // far as a payment can have moved the wallet since.
    private suspend fun highestPaidIndex(
        open: OpenedWallet,
        account: OnchainAccount,
        floor: UInt?,
        paid: Set<String>,
    ): UInt? {
        if (paid.isEmpty()) return null
        // The floor moves only with the highest paid index, so the 1,500 addresses are derived once for each move
        val key = LookAheadKey(floor, open.changes[account] ?: 0)
        val searched = open.lookAheadAddresses[account]?.takeIf { it.key == key }
            ?: LookAheadAddresses(key, deriveLookAhead(open, account, floor))
        open.lookAheadAddresses[account] = searched
        return searched.addresses.filter { it.address in paid }.maxOfOrNull { it.index }
    }

    private suspend fun deriveLookAhead(open: OpenedWallet, account: OnchainAccount, floor: UInt?) =
        open.wallet.addressInfosForAccount(
            addressType = account.addressType.toOnchainAddressType(),
            accountIndex = account.accountIndex,
            keychain = OnchainKeychainKind.EXTERNAL,
            startIndex = floor?.let { it - minOf(it, WATCH_ONLY_LOOK_AHEAD_LEFT) } ?: 0u,
            count = WATCH_ONLY_LOOK_AHEAD_LEFT + WATCH_ONLY_PRE_REVEAL,
        )

    suspend fun facts(): OnchainWalletFacts {
        val open = requireOpen()
        val floors = record(open)
        val loaded = open.wallet.loadedAccounts()
        val primary = open.wallet.primaryAccount()
        return OnchainWalletFacts(
            syncedOnce = floors.syncedOnce,
            completeOnce = floors.completeOnce,
            scanOwed = loaded.any(floors::isScanOwed) ||
                (floors.isTypeLookOwed() && open.typeLook?.isLoaded != true),
            importOwed = loaded.any(floors::isImportOwed),
            syncOwed = loaded.any { floors.isSyncOwed(it) || floors.isBackupIndexSyncOwed(it) },
            isAddressUndecided = floors.isBackupIndexOpen(primary),
            handsOutBeforeScan = floors.isScanOwed(primary) && floors.mayHandOut(primary),
            isRestored = floors.restored,
        )
    }

    /** Without the types that are only loaded for a look, see [typeLook]. */
    override suspend fun monitoredAddressTypes(): List<AddressType> {
        val open = requireOpen()
        return open.wallet.listMonitoredAddressTypes().map { it.toBitkitAddressType() }
            .filter { open.typeLook?.isOnlyLookedAt(it) != true }
    }

    override suspend fun setPrimaryAddressType(type: AddressType) {
        loadAccount(OnchainAccount(type)) { it.setPrimaryAddressType(type.toOnchainAddressType()) }
        opened?.typeLook?.turnOn(type)
    }

    override suspend fun addMonitoredAddressType(type: AddressType) {
        val open = requireOpen()
        val account = OnchainAccount(type)
        val isLoaded = open.typeLook?.isOnlyLookedAt(type) == true && account in open.wallet.loadedAccounts()
        if (!isLoaded) loadAccount(account) { it.addAddressTypeToMonitor(type.toOnchainAddressType()) }
        open.typeLook?.turnOn(type)
    }

    /** One that a look asks for stays loaded until the look ends. */
    override suspend fun removeMonitoredAddressType(type: AddressType) {
        val open = requireOpen()
        if (open.typeLook?.turnOff(type) == true) return
        open.wallet.removeAddressTypeFromMonitor(type.toOnchainAddressType())
    }

    override suspend fun isTypeLookOwed(): Boolean = record(requireOpen()).isTypeLookOwed()

    override suspend fun listedTransactions(): Map<String, OnchainListing>? {
        val open = requireOpen()
        val listingsBefore = open.listings.get()
        if (!open.isApplied()) return null
        return open.wallet.listTransactions()
            .associate { it.txid.lowercase() to OnchainListing(it.confirmationHeight ?: 0u, it.amountSats) }
            .takeIf { open.listings.get() == listingsBefore }
    }

    /**
     * Null while no look runs, and until a scan that ended well covered its types and the events of it were applied.
     */
    override suspend fun typeLook(): OnchainTypeLook? {
        val open = opened ?: return null
        val look = open.typeLook?.takeIf { it.isLoaded && it.types.isNotEmpty() } ?: return null
        val floors = record(open)
        val accounts = look.types.map { OnchainAccount(it) }
        if (accounts.any { floors.isScanOwed(it) || floors.isSyncOwed(it) }) return null
        val listed = listedTransactions() ?: return null
        return OnchainTypeLook(look.types, listed, look.startedAtMs)
    }

    /**
     * The one look for unlisted activities is taken before the types go, see [hideUnlistedLocked]. It waits, and the
     * look stays owed for the next start, when a type could not be loaded.
     */
    override suspend fun endTypeLook(unused: Set<AddressType>): Boolean {
        val open = requireOpen()
        val look = open.typeLook ?: return false
        if (!look.hasGivenUp) hideUnlistedOnce(open, isTypeLookEnding = true)
        return withContext(NonCancellable) {
            storeTurn.withLock {
                if (opened !== open) throw OnchainWalletNotOpen()
                val leaving = unused.map { OnchainAccount(it) }
                    .filter { look.isOnlyLookedAt(it.addressType) && it in open.wallet.loadedAccounts() }
                // A payment can have come since the types were looked at
                if (leaving.any { balance(it).totalSats > 0uL }) return@withLock false
                leaving.forEach { open.wallet.removeAddressTypeFromMonitor(it.addressType.toOnchainAddressType()) }
                if (look.hasGivenUp) {
                    look.giveUp(look.types)
                } else {
                    updateRecord(open) { it.copy(offTypesLooked = true) }
                    open.typeLook = null
                }
                true
            }
        }
    }

    override suspend fun addTypesToTell(types: Set<AddressType>) = changeTypesToTell { it + types.settingsStrings() }

    override suspend fun typesToTell(): Set<AddressType> {
        val open = opened ?: return emptySet()
        val floors = record(open)
        val isLooking = floors.isTypeLookOwed() && open.typeLook?.run { hasGivenUp && types.isEmpty() } != true
        if (isLooking) return emptySet()
        return floors.typesToTell.mapNotNull { it.toAddressType() }.toSet()
    }

    override suspend fun toldTypes(types: Set<AddressType>) = changeTypesToTell { it - types.settingsStrings() }

    private suspend fun changeTypesToTell(change: (Set<String>) -> Set<String>) = storeTurn.withLock {
        updateRecord(requireOpen()) { it.copy(typesToTell = change(it.typesToTell)) }
    }

    private fun Set<AddressType>.settingsStrings(): Set<String> = map { it.toSettingsString() }.toSet()

    override suspend fun accounts(): List<OnchainAccount> = wallet().listOnchainWalletAccounts().map {
        OnchainAccount(it.addressType.toBitkitAddressType(), it.accountIndex)
    }

    /**
     * Loads a watch-only account. With [revealToIndex] its receive addresses up to that index count as handed out
     * from the start, as for an account whose addresses a server gives to payers. That is no address this wallet hands
     * out, so it works while the import or a scan is owed, and the one scan the new account owes covers it.
     * bitkit-core refuses an [xpub] that this wallet's seed does not give.
     */
    suspend fun addAccount(account: OnchainAccount, xpub: String, revealToIndex: UInt? = null) {
        if (revealToIndex != null && revealToIndex > MAX_REVEAL_INDEX) throw OnchainRevealLimitError()
        loadAccount(account, revealToIndex) {
            it.addOnchainWalletAccount(account.addressType.toOnchainAddressType(), account.accountIndex, xpub)
        }
    }

    suspend fun removeAccount(account: OnchainAccount) =
        wallet().removeOnchainWalletAccount(account.addressType.toOnchainAddressType(), account.accountIndex)

    override suspend fun spendableOutputs(): List<OnchainUtxo> =
        wallet().listSpendableOutputs().map { it.toOnchainUtxo() }

    override suspend fun selectUtxos(
        targetSats: ULong,
        satsPerVByte: ULong,
        algorithm: OnchainCoinSelection,
        from: List<OnchainOutpoint>?,
    ): List<OnchainUtxo> = wallet().selectUtxosWithAlgorithm(
        targetAmountSats = targetSats,
        feeRate = satsPerVByte.toFeeRate(),
        algorithm = algorithm.toCoreAlgorithm(),
        utxos = from?.map { it.toCoreOutPoint() },
    ).map { it.toOnchainUtxo() }

    override suspend fun totalFee(
        address: String,
        amountSats: ULong,
        satsPerVByte: ULong,
        utxos: List<OnchainOutpoint>?,
    ): ULong = wallet().calculateTotalFee(
        address = address,
        amountSats = amountSats,
        feeRate = satsPerVByte.toFeeRate(),
        utxosToSpend = utxos?.map { it.toCoreOutPoint() },
    )

    override suspend fun quoteSendAll(
        address: String,
        satsPerVByte: ULong,
        utxos: List<OnchainOutpoint>?,
    ): OnchainSendAllQuote =
        wallet().quoteSendAll(address, satsPerVByte.toFeeRate(), utxos?.map { it.toCoreOutPoint() }).let {
            OnchainSendAllQuote(
                feeSats = it.feeSats,
                recipientAmountSats = it.recipientAmountSats,
                leftOutInputs = it.leftOutInputs,
                leftOutSats = it.leftOutSats,
            )
        }

    override suspend fun cpfpFeeRate(parentTxid: String): ULong =
        wallet().calculateCpfpFeeRate(parentTxid, true, null).toSatsPerVByteCeil()

    override suspend fun cpfpFeeRateForTarget(parentTxid: String, targetSatsPerVByte: ULong): ULong =
        wallet().calculateCpfpFeeRateForTarget(parentTxid, targetSatsPerVByte.toFeeRate(), null).toSatsPerVByteCeil()

    override suspend fun prepareSend(
        address: String,
        amountSats: ULong,
        satsPerVByte: ULong,
        utxos: List<OnchainOutpoint>?,
        walletIndex: Int,
        deadline: Instant?,
    ): PreparedOnchainSend =
        send.prepareSend(readyToSend(walletIndex), address, amountSats, satsPerVByte, utxos, deadline)

    override suspend fun prepareSendAll(
        address: String,
        satsPerVByte: ULong,
        utxos: List<OnchainOutpoint>?,
        walletIndex: Int,
        deadline: Instant?,
    ): PreparedOnchainSend = send.prepareSendAll(readyToSend(walletIndex), address, satsPerVByte, utxos, deadline)

    override suspend fun prepareRetry(
        attempt: OnchainSendAttempt,
        satsPerVByte: ULong,
        deadline: Instant?,
    ): PreparedOnchainSend =
        send.prepareRetry(readyToSend(attempt.walletIndex), attempt, satsPerVByte, deadline)

    override suspend fun prepareCancel(attempt: OnchainSendAttempt): PreparedOnchainSend =
        send.prepareCancel(readyToSend(attempt.walletIndex), attempt) { newAddress(null).address }

    override suspend fun prepareCancelWithRemainingCoins(attempt: OnchainSendAttempt): PreparedOnchainSend =
        send.prepareCancel(readyToSend(attempt.walletIndex), attempt, onlyRemaining = true) { newAddress(null).address }

    override suspend fun missingCoins(attempt: OnchainSendAttempt, syncsFirst: Boolean): Set<OnchainOutpoint>? {
        val open = readyToSend(attempt.walletIndex)
        if (syncsFirst) syncBeforeCancel()
        if (!open.isOpen()) throw OnchainWalletNotOpen()
        return send.missingCoins(open.wallet, attempt).also { if (!open.isOpen()) throw OnchainWalletNotOpen() }
    }

    private suspend fun syncBeforeCancel() = runSuspendCatching { syncForCancel() }.onFailure {
        throw it as? OnchainScanRunning ?: OnchainSendAbandonSyncError()
    }

    override suspend fun pendingBroadcasts(): List<OnchainPendingBroadcastEntry> = send.pendingBroadcasts(wallet())

    override suspend fun rebroadcast(txid: String): OnchainRebroadcastOutcome =
        send.rebroadcast(readyToSend(walletIndex = null).wallet, txid)

    override suspend fun prepareBumpFeeByRbf(txid: String, satsPerVByte: ULong): PreparedOnchainSend {
        val open = readyToSend(walletIndex = null)
        val bump = open.wallet.prepareBumpFeeByRbf(txid, satsPerVByte.toFeeRate())
        return send.wrap(open, bump, address = "", deadline = null)
    }

    override suspend fun prepareAccelerateByCpfp(txid: String, satsPerVByte: ULong): PreparedOnchainSend {
        val open = readyToSend(walletIndex = null)
        val child = open.wallet.prepareAccelerateByCpfp(txid, satsPerVByte.toFeeRate(), null)
        return send.wrap(open, child, address = "", deadline = null)
    }

    override suspend fun sendBoost(
        prepared: PreparedOnchainSend,
        handOn: suspend (txid: String) -> OnchainHandedOn,
    ): OnchainSendOutcome = send.broadcastReplacement(prepared, handOn)

    override suspend fun feePaidBy(txid: String): ULong? = send.feePaidBy(wallet(), txid)

    override suspend fun broadcastStatus(txids: List<String>): OnchainBroadcastStatus =
        send.broadcastStatus(wallet(), txids)

    /**
     * Syncs first, so the answer is read from a fresh view: a cancel built on an old one could replace a payment the
     * payee already sees. A sync that fails is a failed check, not an answer, and so is one that a scan refuses
     * ([OnchainScanRunning]), which the user cannot help by a better connection.
     */
    override suspend fun candidatesNeverReachedNetwork(attempt: OnchainSendAttempt): Boolean {
        val open = readyToSend(attempt.walletIndex)
        syncBeforeCancel()
        if (!open.isOpen()) throw OnchainWalletNotOpen()
        val isNeverReached = send.candidatesNeverReachedNetwork(open.wallet, attempt)
        // The coins are given back on this answer: one of a wallet that was closed or replaced meanwhile is none.
        if (!open.isOpen()) throw OnchainWalletNotOpen()
        return isNeverReached
    }

    override suspend fun confirmedSpender(coins: List<OnchainOutpoint>, notIn: List<String>): OnchainSpender? =
        send.confirmedSpender(wallet(), coins, notIn)

    override suspend fun isCoinGone(attempt: OnchainSendAttempt): Boolean {
        val open = readyToSend(attempt.walletIndex)
        return send.isCoinGone(open.wallet, attempt) && open.isOpen()
    }

    /**
     * The open wallet, once its coins were complete: until then the rules for transactions it does not track, which
     * rest on a complete view, do not hold. A coin the wallet does not know later stays where it is, so an account
     * that is added after that holds back no send. Every prepare, bump and child passes here.
     */
    private suspend fun readyToSend(walletIndex: Int?): OnchainOpenWallet {
        val open = requireOpen()
        if (walletIndex != null && open.walletIndex != walletIndex) throw OnchainWalletNotOpen()
        if (!record(open).completeOnce) throw OnchainWalletScanOwed()
        return OnchainOpenWallet(open.wallet) { opened === open }
    }

    /**
     * After a drain: a child transaction whose answer was lost, or whose link the app died before writing, still
     * marks the received payment it pays for, and one that was dropped no longer does. In its own task: an event
     * effect must not wait for the database. One at a time, so that the last one writes what the wallet told last.
     */
    private fun repairCpfpLinks(open: OpenedWallet) {
        scope.launch {
            runSuspendCatching {
                cpfpLinksTurn.withLock {
                    val links = send.cpfpLinks(open.wallet)
                    if (opened !== open) return@withLock
                    if (links.live.isNotEmpty()) pump.markBoostedBy(links.live)
                    if (links.dropped.isNotEmpty()) pump.unmarkBoostedBy(links.dropped)
                }
            }.onFailure { Logger.warn("Failed to repair child transaction links: ${redacted(it)}", context = TAG) }
        }
    }

    private fun requireOpen(): OpenedWallet = opened ?: throw OnchainWalletNotOpen()

    private fun wallet(): OnchainWalletInterface = requireOpen().wallet

    private suspend fun openLocked(walletIndex: Int): OnchainWalletOpenResult {
        // Not cancellable, so that a wallet is never left half stopped. A failed stop is kept in `unstopped` and
        // tried again when the store turns out to be in use.
        withContext(NonCancellable) { stopLocked() }
        currentCoroutineContext().ensureActive()
        val request = withContext(ioDispatcher) { openRequest(walletIndex) }
        var handle: OnchainWalletInterface? = null
        var isHandedOver = false
        try {
            markLostStore(request)
            val store = openStore(request) { handle = it }
            // Before the record is adopted and any address can leave. A mark that stayed would call the wallet new
            // again after it was used.
            withContext(ioDispatcher) { createdMark.delete(walletIndex) }
            val failedAccounts = request.unsupportedAccounts +
                if (store.accountsLeftOut) addAccountsOneByOne(store.wallet, request.accounts) else emptyList()
            failedAccounts.forEach {
                Logger.error("Failed to load watch-only account '${it.recordId}': ${redacted(it.error)}", context = TAG)
            }
            val tag = adoptFloors(store.wallet, walletIndex)
            val seedMark = seedMark(request.mnemonic, request.passphrase)
            val open = OpenedWallet(store.wallet, walletIndex, tag, seedMark)
            val accounts = store.wallet.loadedAccounts()
            // Before the scan, so that one covers these addresses too
            applyReservedIndexesLogged(open, accounts)
            applyBackupIndexes(open)
            // An account whose reveal fails does not keep the wallet closed. It hands out nothing until one works.
            accounts.forEach { revealToFloor(open, it) }
            currentCoroutineContext().ensureActive()
            val owedScanStopGap = owedScanStopGap(open)
            val importPending = accounts.any(record(open)::isImportOwed)
            opened = open
            isHandedOver = true
            Logger.info(
                "Opened on-chain wallet '$walletIndex', owed stop gap '$owedScanStopGap', " +
                    "import pending '$importPending'",
                context = TAG,
            )
            return OnchainWalletOpenResult(
                replacedCorruptStore = store.replacedCorruptStore,
                owedScanStopGap = owedScanStopGap,
                importPending = importPending,
                failedAccounts = failedAccounts,
                accountStoreError = request.accountStoreError,
            )
        } finally {
            if (!isHandedOver) {
                withContext(NonCancellable) {
                    // Also when the caller was cancelled: a wallet that is not handed over must not keep the store
                    handle?.let { stopHandle(it) }
                }
            }
        }
    }

    private suspend fun openRequest(walletIndex: Int): OpenRequest {
        // The wipe deletes the store before the seed: an open between the two would leave a store of the old wallet
        if (keychain.isWipePendingOrUnreadable()) throw OnchainWalletNotOpen()
        keychain.requireWalletRestoreComplete()
        val mnemonic = keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name) ?: throw ServiceError.MnemonicNotFound()
        val settings = settingsStore.data.first()
        // Accounts that cannot be read must not keep the wallet with the user's own funds closed
        val storedAccounts = runSuspendCatching { watchOnlyAccountStore.load() }
            .onFailure { Logger.error("Failed to read watch-only accounts: ${redacted(it)}", context = TAG) }
        val records = enabledWatchOnlyAccounts(storedAccounts.getOrDefault(emptyList()), walletIndex)
        val (supported, unsupported) = records.partition {
            it.addressType == WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE && it.accountIndex > 0
        }
        val passphrase = keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)
        return OpenRequest(
            walletIndex = walletIndex,
            mnemonic = mnemonic,
            passphrase = passphrase,
            isCreatedHere = createdMark.matches(walletIndex, mnemonic, passphrase),
            config = onchainWalletConfig(settings),
            accounts = supported.map {
                it.id to OnchainWalletAccountConfig(OnchainAddressType.NATIVE_SEGWIT, it.accountIndex.toUInt(), it.xpub)
            },
            unsupportedAccounts = unsupported.map {
                OnchainAccountLoadFailure(it.id, AppError("Unsupported watch-only account"))
            },
            accountStoreError = storedAccounts.exceptionOrNull(),
            electrumUrl = settings.electrumServer,
            storagePath = core.storagePath(walletIndex),
        )
    }

    // Written before the store is opened: afterwards a new store looks like the one that was lost.
    // The gap a seed that is not new owes is written here too, apart from the rest, because whether the record is of
    // this wallet is known only once it is open. It is set at every open, so none is left over from an earlier one.
    private suspend fun markLostStore(request: OpenRequest) {
        val storeExists = core.storeExists(request.storagePath)
        if (!storeExists) deleteStrayMovedJournal(request)
        // Asked at the first open only: afterwards the record knows
        val isFirstOpen = !storeExists && !request.isCreatedHere && floorStore.load(request.walletIndex) == null
        val ldkNodeRan = isFirstOpen && withContext(ioDispatcher) { ldkIndexReader.ldkNodeRan(request.walletIndex) }
        floorStore.update(request.walletIndex) { floors ->
            val marked = when {
                // The store is there and its record is not: the floors file was lost, and with it what was scanned.
                // The floors start again from nothing.
                storeExists && floors == null -> {
                    Logger.error("Found on-chain store '${request.walletIndex}' without its floors", context = TAG)
                    lostOnchainWalletFloors()
                }

                // No open of this seed ended, and nothing of it is there that could be lost
                floors != null && floors.walletTag == null && request.isCreatedHere && !storeExists ->
                    OnchainWalletFloors()

                // A store left a trace in the record and is gone or empty, with or without floors: a sync reveals in
                // the store alone. bitkit-core would open a new one without a word.
                floors != null && floors.isStoreCreated && !storeExists -> {
                    Logger.error("Lost on-chain store '${request.walletIndex}'", context = TAG)
                    floors.withLostStore()
                }

                // A record before the first store: a store found with it later is new, not one whose floors were lost
                else -> floors ?: OnchainWalletFloors(nodeIndexCurrent = ldkNodeRan)
            }
            marked.copy(requestedGap = WIDEST_STOP_GAP.takeUnless { request.isCreatedHere })
        }
    }

    // The record gets the tag of the wallet that opened, which is returned. A record that has it already is this
    // wallet's: what it owes is owed, and the requested gap is discarded. For any other record the request is applied
    // with the import: the seed was used before and not created here, so ldk-node may have run it.
    // A record with another tag is of another seed or network: a wipe removed that wallet's store and not its record.
    // Its floors, its scans and its gap say nothing about this wallet. A record without a tag was written before a
    // wallet opened with it and has no floors of its own: floors in one cannot be told from another wallet's and are
    // dropped with its scans. They can also be this wallet's, so the widest scan is owed, and the import with it.
    // A wallet that owes nothing after that has nothing to look for: its view is complete from the start.
    private suspend fun adoptFloors(wallet: OnchainWalletInterface, walletIndex: Int): String {
        val tag = wallet.tag()
        val loaded = wallet.loadedAccounts()
        floorStore.update(walletIndex) { floors ->
            val isOwn = floors?.walletTag == tag
            val own = when {
                floors == null || isOwn -> floors
                floors.walletTag != null -> null
                floors.floors.isEmpty() -> floors
                else -> OnchainWalletFloors(requiredGap = WIDEST_STOP_GAP, importOwed = true)
            }
            if (floors != null && own !== floors) Logger.warn("Dropped floors of another wallet", context = TAG)
            val adopted = (own ?: OnchainWalletFloors())
                .copy(isStoreCreated = true, walletTag = tag, requestedGap = null)
            val requestedGap = floors?.requestedGap.takeUnless { isOwn }
            val owing = when (requestedGap) {
                null -> adopted
                // Nothing in a record that no open of this wallet finished counts as scanned or imported
                else -> adopted.copy(scanned = emptySet(), imported = emptySet()).requireGap(requestedGap).oweImport()
            }
            val owesNothing = loaded.none { owing.isScanOwed(it) || owing.isImportOwed(it) }
            if (owesNothing) owing.copy(syncedOnce = true, completeOnce = true) else owing
        }
        return tag
    }

    private suspend fun owedScanStopGap(open: OpenedWallet): UInt? {
        val floors = record(open)
        return floors.requiredGap?.takeIf { open.wallet.loadedAccounts().any(floors::isScanOwed) }
    }

    // An open wallet has a record. One that is gone was lost with what was scanned, and it is not written back as if
    // nothing had been in it. It gets back the floors this session knows.
    private suspend fun record(open: OpenedWallet): OnchainWalletFloors =
        open.known(floorStore.load(open.walletIndex) ?: lostOnchainWalletFloors()).withNodeOf(open)

    private suspend fun updateRecord(open: OpenedWallet, transform: (OnchainWalletFloors) -> OnchainWalletFloors) {
        floorStore.update(open.walletIndex) {
            open.known(transform(open.known(it ?: lostOnchainWalletFloors()).withNodeOf(open)))
        }
    }

    // Reveals `account` up to `index` and makes that its floor; `then` is written together with the floor. For an
    // account that is not loaded only the floor is written, and the wallet reveals up to it when the account loads.
    // `index` is above the floor and within MAX_REVEAL_INDEX. Guarded by storeTurn.
    //
    // A main account keeps what a scan covered and owes a sync. A watch-only one owes the scan again, because
    // bitkit-core looks only 20 addresses ahead there.
    private suspend fun raiseFloor(
        open: OpenedWallet,
        account: OnchainAccount,
        index: UInt,
        isLoaded: Boolean,
        then: (OnchainWalletFloors) -> OnchainWalletFloors,
    ) {
        if (account.accountIndex == 0u) {
            raiseMainFloor(open, account, index, isLoaded, then)
            if (isLoaded) revealToFloor(open, account).getOrThrow()
            return
        }
        // Before the wallet has the addresses, so that a death in between costs a scan and not an address. A scan
        // that runs now does not count for the account either, see scan.
        open.changed(account)
        val scannedBefore = record(open).takeIf { account.floorKey() in it.scanned }
        updateRecord(open) { it.unscanned(account) }
        var isRevealed = false
        try {
            // The wallet before the floor, so that an index it refuses becomes no floor
            if (isLoaded) revealTo(open.wallet, account, index)
            isRevealed = true
        } finally {
            // Nothing of it is handed out and the floor stays, so the scan the account had stands. A reveal that
            // fails at every try would otherwise cost a scan each time.
            if (!isRevealed && scannedBefore != null) {
                withContext(NonCancellable) {
                    updateRecord(open) { it.scannedStill(account, scannedBefore.requiredGap) }
                }
            }
        }
        // Once the store has revealed the addresses, their floor is written whatever happens to the caller
        withContext(NonCancellable) { updateRecord(open) { then(it.raise(account, index)) } }
    }

    // Makes the highest index that is reserved for a contact the floor of each of `accounts`. It hands out nothing, so
    // it is not refused while a scan is owed, and it changes nothing for an account whose floor is there already.
    // The caller reveals up to the floors after it. Only account 0 has reserved addresses. Guarded by storeTurn.
    private suspend fun applyReservedIndexes(open: OpenedWallet, accounts: List<OnchainAccount>) {
        val main = accounts.filter { it.accountIndex == 0u }
        if (main.isEmpty()) return
        val reserved = runSuspendCatching { reservedIndexes.highest() }
            .getOrElse { throw OnchainReservedIndexesUnreadable(it) }
        val floors = record(open)
        main.forEach { account ->
            val index = reserved[account.addressType] ?: return@forEach
            val floor = floors.floorOf(account)
            if (floor != null && index <= floor) return@forEach
            if (index > MAX_REVEAL_INDEX) {
                // Only a damaged backup has one, and no wallet reaches it
                Logger.error("Refused the reserved index of '${account.floorKey()}': out of range", context = TAG)
                return@forEach
            }
            open.floorRaises++
            raiseMainFloor(open, account, index, isLoaded = true)
        }
    }

    // For the steps that hand out nothing: they go on without the reserved indexes, and newAddress asks again
    private suspend fun applyReservedIndexesLogged(open: OpenedWallet, accounts: List<OnchainAccount>) {
        try {
            applyReservedIndexes(open, accounts)
        } catch (error: OnchainReservedIndexesUnreadable) {
            Logger.error("Failed to read the indexes reserved for contacts: ${redacted(error)}", context = TAG)
        }
    }

    // Makes the receive indexes of a restored backup floors, as far as each is plausible by itself: at most
    // BACKUP_INDEX_REACH above the floor. Another one stays for decideBackupIndexes. An account that is not loaded gets
    // its floor alone, as in raiseFloor. The caller reveals up to the floors after it. Guarded by storeTurn.
    private suspend fun applyBackupIndexes(open: OpenedWallet) {
        val floors = record(open)
        if (floors.backupIndexes.isEmpty()) return
        val loaded = open.wallet.loadedAccounts()
        OnchainLdkIndexImport.mainAccounts.forEach { account ->
            val index = floors.backupIndexes[account.floorKey()] ?: return@forEach
            if (floors.isNearFloor(account, index)) {
                takeBackupIndex(open, account, index, isLoaded = account in loaded)
            }
        }
    }

    private fun OnchainWalletFloors.isNearFloor(account: OnchainAccount, index: UInt): Boolean =
        index <= MAX_REVEAL_INDEX && index <= (floorOf(account) ?: 0u) + BACKUP_INDEX_REACH

    private suspend fun takeBackupIndex(open: OpenedWallet, account: OnchainAccount, index: UInt, isLoaded: Boolean) {
        if (record(open).floorOf(account)?.let { index <= it } == true) {
            updateRecord(open) { it.withoutBackupIndex(account) }
            return
        }
        open.floorRaises++
        raiseMainFloor(open, account, index, isLoaded) { it.withoutBackupIndex(account) }
    }

    // Decides the receive indexes of a restored backup that applyBackupIndexes left, once a scan covered the account
    // and its events were applied: one is taken when a payment to an address at most BACKUP_INDEX_REACH below it is
    // known, and dropped for good when none is. A failure leaves it to the next sync. Takes storeTurn.
    private suspend fun decideBackupIndexes(open: OpenedWallet, scansBefore: Int) = runSuspendCatching {
        val floors = record(open)
        val scanned = OnchainLdkIndexImport.mainAccounts
            .filter { floors.isBackupIndexOpen(it) && !floors.isScanOwed(it) }
        if (scanned.isEmpty() || floors.scanEventsUnread) return@runSuspendCatching
        val paid = paidAddresses(open)
        // One that cannot be read could be the payment an index needs, so nothing is decided without it
        if (!isEveryPaymentRead(open)) {
            Logger.warn("Left the backup's receive indexes open: a transaction has no details", context = TAG)
            return@runSuspendCatching
        }
        scanned.forEach { account ->
            val index = floors.backupIndexes.getValue(account.floorKey())
            val isPaid = index <= MAX_REVEAL_INDEX && isPaidBelow(open, account, index, paid)
            storeTurn.withLock {
                if (opened !== open || open.scansRecorded != scansBefore) return@runSuspendCatching
                if (record(open).backupIndexes[account.floorKey()] != index) return@withLock
                if (isPaid || record(open).isNearFloor(account, index)) {
                    val isLoaded = account in open.wallet.loadedAccounts()
                    takeBackupIndex(open, account, index, isLoaded)
                    if (isLoaded) revealToFloor(open, account)
                } else {
                    Logger.warn("Dropped the backup's receive index of '${account.floorKey()}'", context = TAG)
                    updateRecord(open) { it.withoutBackupIndex(account) }
                }
                onFactsChanged()
            }
        }
    }.onFailure { Logger.warn("Failed to decide the receive indexes of the backup: ${redacted(it)}", context = TAG) }

    // Details that never come, or events that cannot be applied, would hold back the addresses for ever. So an index
    // that a sync leaves undecided is dropped at the BACKUP_INDEX_SYNCS-th one after the scan.
    private suspend fun countBackupIndexSync(open: OpenedWallet) = withContext(NonCancellable) {
        runSuspendCatching {
            storeTurn.withLock {
                if (opened !== open) return@withLock
                val floors = record(open)
                val left = OnchainLdkIndexImport.mainAccounts
                    .filter { floors.isBackupIndexOpen(it) && !floors.isScanOwed(it) }
                if (left.isEmpty()) return@withLock
                updateRecord(open) { known ->
                    left.fold(known) { all, account -> all.backupIndexLeft(account, BACKUP_INDEX_SYNCS) }
                }
                val counted = record(open)
                left.filterNot { counted.isBackupIndexOpen(it) }.forEach {
                    Logger.warn("Gave up the backup's receive index of '${it.floorKey()}'", context = TAG)
                    onFactsChanged()
                }
            }
        }.onFailure { Logger.warn("Failed to count a sync for the backup: ${redacted(it)}", context = TAG) }
    }

    // A payment above `index` needs no look: the wallet is past `index` then, whatever is decided
    private suspend fun isPaidBelow(open: OpenedWallet, account: OnchainAccount, index: UInt, paid: Set<String>) =
        paid.isNotEmpty() && open.wallet.addressInfosForAccount(
            addressType = account.addressType.toOnchainAddressType(),
            accountIndex = account.accountIndex,
            keychain = OnchainKeychainKind.EXTERNAL,
            startIndex = index - minOf(index, BACKUP_INDEX_REACH),
            count = BACKUP_INDEX_REACH + 1u,
        ).any { it.address in paid }

    // One write, before the store reveals: a death in between leaves an account that hands out nothing, and a reveal
    // that keeps failing changes nothing further. The caller reveals up to the floor. Guarded by storeTurn.
    private suspend fun raiseMainFloor(
        open: OpenedWallet,
        account: OnchainAccount,
        index: UInt,
        isLoaded: Boolean,
        then: (OnchainWalletFloors) -> OnchainWalletFloors = { it },
    ) {
        // A sync or a scan that runs now may have begun without these addresses
        open.raised(account)
        if (isLoaded) open.belowFloor += account
        withContext(NonCancellable) { updateRecord(open) { then(it.reserved(account, index)) } }
        onSyncOwed()
    }

    // Starts the import for a wallet with an account that owes it and waits a short time for it. For a wallet
    // without one it starts nothing, and so waits for no other wallet's read. The import and its read of VSS run in
    // the service scope, tied to no caller: the read may not end when it is cancelled, and the import goes on after
    // the sync that started it has stopped waiting. A cancelled caller stops waiting at once. Both end at the
    // import's deadline.
    private suspend fun importDuringSync(open: OpenedWallet) {
        val pending = runSuspendCatching { accountsToImport(open, reread = false) }.getOrDefault(emptyList())
        if (pending.isEmpty()) return
        val importing = scope.launch {
            runSuspendCatching {
                open.importTurn.withLock {
                    // Read in the turn: a sync that waited for a failed import does not try again right after it
                    if (!isImportPutOff(open)) importPending(open, reread = false)
                }
            }.onFailure {
                // Stopped or wiped meanwhile: there is nothing left to import for
                if (it is OnchainWalletNotOpen) return@onFailure
                Logger.warn("Failed to import the address indexes of ldk-node: ${redacted(it)}", context = TAG)
            }
        }
        withTimeoutOrNull(LDK_IMPORT_GRACE) { importing.join() }
    }

    // A time further away than the pause comes from a clock that was set back
    private fun isImportPutOff(open: OpenedWallet): Boolean {
        val waitMs = (open.importRetryAtMs ?: return false) - clock.nowMs()
        return waitMs > 0 && waitMs <= IMPORT_RETRY_INTERVAL.inWholeMilliseconds
    }

    // Guarded by the wallet's import turn
    private suspend fun importPending(open: OpenedWallet, reread: Boolean) {
        runSuspendCatching { readAndApplyImport(open, reread) }.onFailure {
            open.importRetryAtMs = clock.nowMs() + IMPORT_RETRY_INTERVAL.inWholeMilliseconds
        }.getOrThrow()
    }

    private suspend fun readAndApplyImport(open: OpenedWallet, reread: Boolean) {
        val pending = accountsToImport(open, reread)
        if (pending.isEmpty()) return
        val suffixes = OnchainLdkIndexImport.storageSuffixes(pending)
        // Null when the store has no answer and never will
        val indexes = runSuspendCatching { readLdkIndexes(open, suffixes) }.getOrElse {
            if (it !is OnchainLdkImportError || !it.isFinal) throw it
            // Whether the recovery scan stands in is decided for each account: one that owes no import owes none
            val message = "Found no index of ldk-node to import '${it::class.simpleName}'"
            // Normal for a wallet that ldk-node cannot have run before and whose store never held an index
            val isNormal = it is OnchainLdkImportError.EmptyStore &&
                storeTurn.withLock { record(open) }.run { !importOwed && imported.isEmpty() }
            if (isNormal) Logger.info(message, context = TAG) else Logger.error(message, context = TAG)
            null
        }
        storeTurn.withLock {
            // Not for a wallet that was stopped or wiped meanwhile: this would bring back the record a wipe removed
            if (opened !== open) throw OnchainWalletNotOpen()
            val loaded = open.wallet.loadedAccounts()
            // One account that fails does not hold back the others
            var firstError: Throwable? = null
            pending.forEach { account ->
                // Null for an account the store has no answer for, and for every account of a store without any
                val stored = indexes?.get(account.ldkStorageSuffix)
                    ?.takeIf { it.state != OnchainLdkIndexState.UNREADABLE }
                    ?.storedIndexes
                runSuspendCatching { applyImport(open, account, stored, isLoaded = account in loaded) }
                    .onFailure { firstError = firstError ?: it }
            }
            // Above what was imported, so only now. A reveal that fails is tried again before the next sync.
            applyBackupIndexes(open)
            loaded.filter { it in open.belowFloor }.forEach { revealToFloor(open, it) }
            firstError?.let { throw it }
        }
        open.importRetryAtMs = null
        Logger.info("Imported the address indexes of ldk-node for '${pending.size}' accounts", context = TAG)
    }

    // The mnemonic and passphrase are read again here and passed on, never kept. They must be the ones the wallet was
    // opened with: the keychain may hold another seed by now, and its store says nothing about this wallet.
    private suspend fun readLdkIndexes(open: OpenedWallet, suffixes: List<String>): Map<String, OnchainLdkRevealIndex> {
        val (mnemonic, passphrase) = withContext(ioDispatcher) {
            val mnemonic = keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)
                ?: throw ServiceError.MnemonicNotFound()
            // An empty passphrase is no passphrase
            mnemonic to keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)?.takeIf { it.isNotEmpty() }
        }
        if (!seedMark(mnemonic, passphrase).contentEquals(open.seedMark)) throw OnchainLdkImportError.SeedChanged()
        val answer = OnchainLdkIndexImport.withDeadline(LDK_IMPORT_TIMEOUT, scope) {
            ldkIndexReader.read(open.walletIndex, suffixes, mnemonic, passphrase)
        }
        return OnchainLdkIndexImport.bySuffix(answer, suffixes)
    }

    // Account 0 of every address type, loaded or not, the loaded accounts and the watch-only accounts on record, as
    // far as they were not imported, or all of them for a reread. Empty for a wallet that owes no import.
    private suspend fun accountsToImport(open: OpenedWallet, reread: Boolean): List<OnchainAccount> =
        storeTurn.withLock {
            if (opened !== open) throw OnchainWalletNotOpen()
            val floors = record(open)
            if (!reread && !floors.importOwed) return@withLock emptyList()
            // Also the watch-only accounts that did not load: their floor is there when they do
            val accounts = OnchainLdkIndexImport.mainAccounts + open.wallet.loadedAccounts() +
                watchOnlyAccountsOnRecord(open.walletIndex)
            accounts.distinct().filter { reread || floors.isImportOwed(it) }
        }

    // The accounts ldk-node loaded: the tracked native segwit ones
    private suspend fun watchOnlyAccountsOnRecord(walletIndex: Int): List<OnchainAccount> {
        val records = runSuspendCatching { watchOnlyAccountStore.load() }.getOrDefault(emptyList())
        return trackedAccounts(records, walletIndex)
    }

    private fun trackedAccounts(records: List<WatchOnlyAccountRecord>, walletIndex: Int): List<OnchainAccount> =
        trackedWatchOnlyAccounts(records, walletIndex).keys.toList()

    // One account's part of the import. `stored` is what ldk-node stored for it, and null when the store has no
    // answer. Every step is written when it is done, so an import that dies or fails half way goes on from there, and
    // one that is repeated changes nothing. Guarded by storeTurn.
    private suspend fun applyImport(
        open: OpenedWallet,
        account: OnchainAccount,
        stored: List<UInt>?,
        isLoaded: Boolean,
    ) {
        val floors = record(open)
        // No answer says nothing new about an account that was imported
        if (stored == null && !floors.isImportOwed(account)) return
        val isUnread = stored == null
        if (isUnread != account.floorKey() in floors.unreadIndex) updateRecord(open) { it.unread(account, isUnread) }
        val inRange = stored.orEmpty().filter { it <= MAX_REVEAL_INDEX }
        // What ldk-node stored says which address is the next one, unless a part of it cannot be true
        val isKnown = inRange.isNotEmpty() && inRange.size == stored?.size
        var index = inRange.maxOrNull()
        val floor = floors.floorOf(account)
        if (stored == null || inRange.size < stored.size) {
            // What ldk-node handed out is not known, so the widest scan stands in for it
            if (stored == null) {
                updateRecord(open) { it.requireGap(WIDEST_STOP_GAP).unindexed(account) }
            } else {
                // Not an index a wallet reaches. As a floor it would slow every later open, and it says nothing true
                // about what was handed out. An index in range beside it still counts.
                Logger.error("Refused the index ldk-node stored for '${account.floorKey()}'", context = TAG)
                val isNews = index != null && (floor == null || index > floor)
                // A scan that runs now began before this was known
                if (isNews || account.floorKey() !in floors.refusedIndex) open.changed(account)
                updateRecord(open) { it.refused(account, isNews) }
            }
            // Every account above 0 is a watch-only one, which released versions revealed that far in advance. The
            // account's own index says so, not the store of the watch-only accounts, which can fail to load.
            if (account.accountIndex > 0u) index = maxOf(index ?: 0u, WATCH_ONLY_PRE_REVEAL)
        }
        if (index == null || (floor != null && index <= floor)) {
            // ldk-node revealed nothing of this account, or nothing above its floor, so no scan is owed for it
            updateRecord(open) {
                if (isKnown) it.imported(account).indexed(account).accepted(account) else it.imported(account)
            }
            return
        }
        open.floorRaises++
        raiseFloor(open, account, index, isLoaded) {
            if (isKnown) it.imported(account).indexed(account).accepted(account) else it.imported(account)
        }
    }

    // Tells whether a mnemonic and passphrase read later are the ones of an open. Kept in memory only.
    private fun seedMark(mnemonic: String, passphrase: String?): ByteArray =
        MessageDigest.getInstance("SHA-256").run {
            update(seedMarkSalt)
            update(mnemonic.encodeToByteArray())
            update(0.toByte())
            update(passphrase.orEmpty().encodeToByteArray())
            digest()
        }

    private suspend fun openStore(request: OpenRequest, onHandle: (OnchainWalletInterface) -> Unit): OpenedStore {
        var accounts = request.accounts.map { it.second }
        var replacedCorruptStore = false
        var stoppedLeftovers = false
        repeat(MAX_OPEN_ATTEMPTS) {
            val error = openOnce(request, accounts, onHandle).fold(
                onSuccess = { return OpenedStore(it, replacedCorruptStore, accounts.size < request.accounts.size) },
                onFailure = { it },
            )
            currentCoroutineContext().ensureActive()
            when (error) {
                is OnchainWalletException.StoreCorrupt if !replacedCorruptStore -> {
                    deleteCorruptStore(request, error)
                    replacedCorruptStore = true
                }

                is OnchainWalletException.StoreInUse if !stoppedLeftovers -> {
                    stoppedLeftovers = true
                    stopUnstopped()
                }

                is OnchainWalletException.StoreInUse -> throw OnchainWalletOpenError.StoreInUse(error)

                is OnchainWalletException.SeedMismatch,
                is OnchainWalletException.NetworkMismatch,
                -> throw OnchainWalletOpenError.StoreOfAnotherWallet(error)

                is OnchainWalletException.StoreUnsupportedVersion ->
                    throw OnchainWalletOpenError.AppUpdateRequired(error)

                else -> {
                    if (accounts.isEmpty() || !error.mayComeFromAnAccount()) throw error
                    // The error does not say which account it is about, so the wallet opens without the watch-only
                    // ones and they are loaded one by one after it, which names the ones that fail
                    Logger.warn(
                        "Failed to open with watch-only accounts, opening without them: ${redacted(error)}",
                        context = TAG,
                    )
                    accounts = emptyList()
                }
            }
        }
        error("Every open failure either ends the open or can happen once")
    }

    private suspend fun openOnce(
        request: OpenRequest,
        accounts: List<OnchainWalletAccountConfig>,
        onHandle: (OnchainWalletInterface) -> Unit,
    ): Result<OnchainWalletInterface> = withContext(NonCancellable) {
        // Not cancellable: bitkit-core opens the store either way, and a wallet nobody holds could not be stopped
        runSuspendCatching {
            core.open(
                mnemonic = request.mnemonic,
                passphrase = request.passphrase,
                config = request.config.copy(onchainWalletAccounts = accounts),
                electrumUrl = request.electrumUrl,
                storagePath = request.storagePath,
            ).also(onHandle)
        }
    }

    private suspend fun deleteCorruptStore(request: OpenRequest, error: OnchainWalletException.StoreCorrupt) {
        // The loss is written before the store goes, so it is known however far the rest gets. A failure to write
        // it leaves the store where it is.
        floorStore.update(request.walletIndex) { (it ?: OnchainWalletFloors()).withLostStore() }
        Logger.error(
            "Deleting corrupt on-chain store '${request.walletIndex}': ${redacted(error.reason)}",
            context = TAG,
        )
        // Before the store: a death in between leaves a store that is still found corrupt
        deleteStrayMovedJournal(request)
        core.deleteStore(request.storagePath)
        // The store that replaces it numbers its events from the start
        pump.forgetFailures(request.walletIndex)
    }

    // The open does not depend on it: only a store that is moved aside later does
    private suspend fun deleteStrayMovedJournal(request: OpenRequest) = withContext(ioDispatcher) {
        runSuspendCatching { core.deleteStrayMovedJournal(request.storagePath) }
            .onFailure { Logger.warn("Failed to delete a left moved journal: ${redacted(it)}", context = TAG) }
        Unit
    }

    private suspend fun addAccountsOneByOne(
        wallet: OnchainWalletInterface,
        accounts: List<Pair<String, OnchainWalletAccountConfig>>,
    ): List<OnchainAccountLoadFailure> = accounts.mapNotNull { (recordId, account) ->
        runSuspendCatching { wallet.addOnchainWalletAccount(account.addressType, account.accountIndex, account.xpub) }
            .exceptionOrNull()
            ?.let { OnchainAccountLoadFailure(recordId, it) }
    }

    private suspend fun loadAccount(
        account: OnchainAccount,
        revealToIndex: UInt? = null,
        load: suspend (OnchainWalletInterface) -> Unit,
    ) = storeTurn.withLock {
        val open = requireOpen()
        // A scan that runs now may have planned the account as it was before, see scan
        open.changed(account)
        // Until the reveal below has worked, whatever happens to the caller in between
        open.belowFloor += account
        withContext(NonCancellable) { load(open.wallet) }
        applyReservedIndexesLogged(open, listOf(account))
        revealToFloor(open, account).getOrThrow()
        val floor = record(open).floorOf(account)
        if (revealToIndex != null && (floor == null || floor < revealToIndex)) {
            raiseFloor(open, account, revealToIndex, isLoaded = true) { it }
        }
    }

    private suspend fun scan(open: OpenedWallet, stopGap: UInt) {
        val scanned = try {
            scanAndRecord(open, stopGap)
        } finally {
            // From here on syncs are not refused any more: the drain is no part of the scan
            open.calls.endScan()
        }
        // Also after a scan that failed: it may have stored events before it did
        drain(open)
        scanned.getOrThrow()
    }

    private suspend fun scanAndRecord(open: OpenedWallet, stopGap: UInt): Result<OnchainSyncResult> {
        // An account that is loaded from here on, or that is below its floor now, may be in bitkit-core's plan as it
        // was before, so the scan does not count for it. A watch-only one that is revealed neither. A main account
        // whose floor rises stays covered and owes a sync after the scan.
        val before = storeTurn.withLock {
            applyReservedIndexesLogged(open, open.wallet.loadedAccounts())
            applyBackupIndexes(open)
            // An account whose reveal failed is tried again first, so that this scan can count for it
            open.belowFloor.toList().forEach { revealToFloor(open, it) }
            ViewBeforeScan(open.changes.toMap(), open.belowFloor.toSet(), open.atFloor(open.wallet.loadedAccounts()))
        }
        val scanned = open.listing { runSuspendCatching { open.wallet.fullScan(stopGap) } }
        // Before the drain: dying in it then repeats no scan and holds back no address
        withContext(NonCancellable) {
            storeTurn.withLock {
                // Only for the wallet that was scanned: a store replaced meanwhile needs a scan of its own
                if (opened !== open) return@withLock
                val result = scanned.getOrNull() ?: return@withLock
                val covered = result.syncedAccounts
                    .filter { it.kind == OnchainSyncKind.FULL_SCAN }
                    .map { OnchainAccount(it.account.addressType.toBitkitAddressType(), it.account.accountIndex) }
                    .filter { open.changes[it] == before.changes[it] && it !in before.belowFloor }
                val loaded = open.wallet.loadedAccounts()
                val asked = open.stillAtFloor(before.atFloor)
                updateRecord(open) {
                    val isUnread = it.scanEventsUnread || it.isRestoreScanOwed(loaded)
                    it.scanned(stopGap, covered).synced(asked).completeWhenScanned(loaded).reached(result.tipHeight)
                        .copy(scanEventsUnread = isUnread)
                }
                open.scansRecorded++
                Logger.info("Ran full scan with stop gap '$stopGap' of '${covered.size}' accounts", context = TAG)
            }
        }
        return scanned
    }

    // Applies the wallet's pending events. A failure is logged and returned: the events stay in the store, and the
    // sync or scan they came with stands.
    // The wallet's turn is taken for one read of events at a time, never for the drain: a new address, an open, a
    // stop and a wipe wait for one read at most, and a drain of a wallet that was stopped meanwhile ends there.
    // Not to be called with storeTurn held.
    private suspend fun drain(open: OpenedWallet): Result<OnchainEventDrainResult> {
        val inTurn = OnchainEventTurn { read ->
            storeTurn.withLock {
                if (opened !== open) throw OnchainWalletNotOpen()
                read(record(open).restoreFacts(open.wallet.loadedAccounts()))
            }
        }
        val scansBefore = open.scansRecorded
        val listingsBefore = open.listings.get()
        return runSuspendCatching { pump.drain(open.wallet, open.walletIndex, inTurn) }
            .onSuccess {
                scanEventsRead(open, scansBefore)
                // Before a look can end: an account it turns off again is decided with it
                decideBackupIndexes(open, scansBefore)
                open.appliedUpTo(listingsBefore)
                repairCpfpLinks(open)
                if (it.skippedTxids.isEmpty()) return@onSuccess
                Logger.error("Gave up '${it.skippedTxids.size}' on-chain events", context = TAG)
            }
            .onFailure { Logger.warn("Failed to apply on-chain events: ${redacted(it)}", context = TAG) }
            .also { _drains.tryEmit(Unit) }
    }

    // A drain read every event there was when it began. A scan that was recorded since can have left more, and its own
    // drain ends the mark. One that cannot be written stays, and the next drain ends it.
    private suspend fun scanEventsRead(open: OpenedWallet, scansBefore: Int) = withContext(NonCancellable) {
        runSuspendCatching {
            storeTurn.withLock {
                if (opened !== open || open.scansRecorded != scansBefore) return@withLock
                if (record(open).scanEventsUnread) updateRecord(open) { it.copy(scanEventsUnread = false) }
            }
        }.onFailure { Logger.warn("Failed to record that the scan was read: ${redacted(it)}", context = TAG) }
    }

    // Runs at the end of every sync and of every owed scan. Takes storeTurn, so it must not be called with it held.
    private suspend fun hideUnlistedOnce(open: OpenedWallet, isTypeLookEnding: Boolean = false) {
        val isOwed = runSuspendCatching { record(open).isUnlistedOwed() }.getOrDefault(false)
        // A caller that finds the look being taken leaves it to that one and does not wait for it
        if (!isOwed || !unlistedLook.tryLock()) return
        try {
            storeTurn.withLock { hideUnlistedLocked(open, isTypeLookEnding) }
        } finally {
            unlistedLook.unlock()
        }
    }

    // The one look for unconfirmed activities the store does not list that a store of a seed used before owes, taken
    // once no loaded account owes a scan or a sync, every watch-only account on record is loaded, and the address types
    // that are off were looked at or are loaded for that: until then the store may not list everything the wallet has.
    // A type that is off after its look has no open payment.
    // A failure is logged and changes nothing else: the scan and its mark stand, addresses are handed out, and the
    // look is tried again after a later sync. It never starts a scan. Guarded by storeTurn.
    private suspend fun hideUnlistedLocked(open: OpenedWallet, isTypeLookEnding: Boolean) {
        if (opened !== open) return
        runSuspendCatching {
            val floors = record(open)
            if (!floors.isUnlistedOwed()) return@runSuspendCatching
            val loaded = open.wallet.loadedAccounts()
            val isOwed = loaded.any { floors.isScanOwed(it) || floors.isSyncOwed(it) }
            // A watch-only account that did not load is not in the wallet's list, and its payments are activities of
            // this wallet: they must not be taken for unlisted. Accounts that cannot be read are not known to be in.
            val isComplete = loaded.containsAll(trackedAccounts(watchOnlyAccountStore.load(), open.walletIndex))
            val areTypesKnown = isTypeLookEnding || !floors.isTypeLookOwed()
            if (!isOwed && isComplete && areTypesKnown) {
                pump.hideUnlisted(open.wallet)
                withContext(NonCancellable) { updateRecord(open) { it.copy(unlistedHidden = true) } }
            }
        }.onFailure {
            Logger.warn("Failed to hide the activities the wallet does not list: ${redacted(it)}", context = TAG)
        }
    }

    // Reveals at every open and load, with no record of what was revealed before: bitkit-core ignores an index at or
    // below the one its store has, and a record could say "revealed" about a store that was replaced since.
    // Guarded by storeTurn.
    private suspend fun revealToFloor(open: OpenedWallet, account: OnchainAccount): Result<Unit> {
        val floor = record(open).floorOf(account)
        if (floor == null) {
            open.belowFloor -= account
            return Result.success(Unit)
        }
        open.belowFloor += account
        return runSuspendCatching {
            revealTo(open.wallet, account, floor)
            open.belowFloor -= account
        }.onFailure {
            Logger.error("Failed to reveal an on-chain account to its floor: ${redacted(it)}", context = TAG)
        }
    }

    private suspend fun revealTo(wallet: OnchainWalletInterface, account: OnchainAccount, index: UInt) {
        val addressType = account.addressType.toOnchainAddressType()
        var reachedIndex: UInt? = null
        while (true) {
            val error = runSuspendCatching {
                wallet.revealReceiveAddressesToAccount(addressType, account.accountIndex, index)
            }.exceptionOrNull() ?: return
            // One call goes a limited way ahead and names how far. Go there and ask again, while that gets further.
            // A caller that gave up is not kept waiting for a high index.
            currentCoroutineContext().ensureActive()
            val stepIndex = (error as? OnchainWalletException.RevealLimitExceeded)?.maxIndex ?: throw error
            if (reachedIndex != null && stepIndex <= reachedIndex) throw error
            wallet.revealReceiveAddressesToAccount(addressType, account.accountIndex, stepIndex)
            reachedIndex = stepIndex
        }
    }

    private suspend fun stopLocked(): Result<Unit> {
        val current = opened ?: return Result.success(Unit)
        opened = null
        current.calls.close()
        return stopHandle(current.wallet)
    }

    private suspend fun stopHandle(wallet: OnchainWalletInterface): Result<Unit> =
        runSuspendCatching { wallet.stop() }.onFailure {
            unstopped += wallet
            Logger.error("Failed to stop on-chain wallet: ${redacted(it)}", context = TAG)
        }

    private suspend fun stopUnstopped() {
        val wallets = unstopped.toList()
        unstopped.clear()
        wallets.forEach { stopHandle(it) }
    }

    // Tells the wallets of two seeds or networks apart without storing anything of either: part of a hash of an
    // account public key. The key itself is never stored or logged.
    private suspend fun OnchainWalletInterface.tag(): String = MessageDigest.getInstance("SHA-256")
        .digest(exportOnchainWalletAccountXpub(OnchainAddressType.NATIVE_SEGWIT, 0u).encodeToByteArray())
        .take(WALLET_TAG_BYTES)
        .joinToString("") { "%02x".format(it) }

    private suspend fun OnchainWalletInterface.primaryAccount(): OnchainAccount =
        OnchainAccount(listMonitoredAddressTypes().first().toBitkitAddressType())

    private suspend fun OnchainWalletInterface.loadedAccounts(): List<OnchainAccount> =
        listMonitoredAddressTypes().map { OnchainAccount(it.toBitkitAddressType()) } +
            listOnchainWalletAccounts().map { OnchainAccount(it.addressType.toBitkitAddressType(), it.accountIndex) }
}

/** The on-chain wallet is closed, or owes a look before it hands out an address: it can later. */
internal fun Throwable.isOnchainWalletWaiting(): Boolean = this is OnchainWalletNotOpen || this is OnchainWalletScanOwed

private val KEY_SHAPED = Regex("[A-Za-z]p(ub|rv)[1-9A-HJ-NP-Za-km-z]{20,}")

/**
 * An error as it goes to the log. bitkit-core's errors carry no key today, but their text comes from the libraries
 * below it, so anything shaped like an extended key is cut out.
 */
internal fun redacted(error: Throwable): String = redacted(error.toString())

internal fun redacted(text: String): String = text.replace(KEY_SHAPED, "<key>")

private data class LookAheadKey(val floor: UInt?, val change: Int)

private class LookAheadAddresses(val key: LookAheadKey, val addresses: List<OnchainAddressInfo>)

private class OpenedWallet(
    val wallet: OnchainWalletInterface,
    val walletIndex: Int,
    private val tag: String,
    val seedMark: ByteArray,
) {
    /**
     * One import at a time. A second caller waits and then finds nothing left to read. Each open has its own, so
     * that a wallet does not wait for the read of the wallet before it.
     */
    val importTurn = Mutex()

    val calls = OnchainNetworkCalls()

    /** Guards the two sets below: the transactions that were read, and the addresses they pay. */
    val lookAheadTurn = Mutex()
    val readForLookAhead = mutableSetOf<String>()
    val paidAddresses = mutableSetOf<String>()

    /** Held by the one look for paid indexes that runs. It guards the two below, and nobody waits for it. */
    val paidLookTurn = Mutex()

    /** How many paid addresses and which accounts that look had, for while a transaction has no details. */
    var paidLook: Pair<Int, List<OnchainAccount>>? = null

    /** The receive addresses that look derived, one after the other. */
    val receiveAddresses = mutableMapOf<OnchainAccount, MutableList<OnchainAddressInfo>>()

    /** Set when an import failed: the syncs before this time do not try again. `importLdkIndexes` does. */
    @Volatile
    var importRetryAtMs: Long? = null

    /**
     * How often an account was loaded, or a watch-only one was raised: a scan that ran meanwhile does not count for it.
     * Guarded by the service's store turn.
     */
    val changes = mutableMapOf<OnchainAccount, Int>()

    /** The addresses the last look ahead searched for payments. Guarded by the service's store turn. */
    val lookAheadAddresses = mutableMapOf<OnchainAccount, LookAheadAddresses>()

    fun changed(account: OnchainAccount) {
        changes[account] = (changes[account] ?: 0) + 1
    }

    /** How often a main account was raised to a known index. Only the owed sync looks at it. Same turn. */
    private val raises = mutableMapOf<OnchainAccount, Int>()

    fun raised(account: OnchainAccount) {
        raises[account] = (raises[account] ?: 0) + 1
    }

    /** Those of [loaded] that a sync or scan which begins now asks up to their floor, as [stillAtFloor] takes them. */
    fun atFloor(loaded: Collection<OnchainAccount>): Map<OnchainAccount, Int> =
        loaded.filter { it !in belowFloor }.associateWith { raises[it] ?: 0 }

    /** Those of [before] whose floor did not rise since. */
    fun stillAtFloor(before: Map<OnchainAccount, Int>): Set<OnchainAccount> =
        before.filter { (account, count) -> (raises[account] ?: 0) == count }.keys

    /** How often the import or a reservation raised a floor or began to. Guarded by the service's store turn. */
    var floorRaises = 0

    /** Counts the scans on record, for a drain that has to know of one that ended meanwhile. */
    @Volatile
    var scansRecorded = 0

    /** What was listed when the running sync began, for a restored wallet before its scan. */
    @Volatile
    var listedBeforeSync: Set<String>? = null

    /** The look at the address types that are off, from the loading of the types to its end. */
    @Volatile
    var typeLook: TypeLook? = null

    /** Counts the begins and the ends of the calls that can change what the wallet lists. */
    val listings = AtomicInteger(1)
    private val appliedListings = AtomicInteger(0)

    suspend fun <T> listing(call: suspend () -> T): T {
        listings.incrementAndGet()
        return try {
            call()
        } finally {
            listings.incrementAndGet()
        }
    }

    /** A drain that began at [count] has applied every event there was. */
    fun appliedUpTo(count: Int) {
        appliedListings.updateAndGet { maxOf(it, count) }
    }

    /** Whether the activities have everything the wallet lists. */
    fun isApplied(): Boolean = appliedListings.get() == listings.get()

    /** Accounts with a floor the store was not revealed to. Guarded by the service's store turn. */
    val belowFloor = mutableSetOf<OnchainAccount>()

    private var floors = emptyMap<String, UInt>()

    /**
     * [record] with the floors this session saw, which it then remembers, and with the tag of this wallet: a record
     * that was lost during the session and is written again must not look like one that any seed may take over.
     * Floors only rise.
     */
    @Synchronized
    fun known(record: OnchainWalletFloors): OnchainWalletFloors =
        record.withFloors(floors).copy(walletTag = tag).also { floors = it.floors }
}

private const val MAX_TYPE_LOOK_FAILURES = 3

/** A look at the address types that the settings did not name when it began. [isLoaded] once all of them are. */
private class TypeLook(types: Set<AddressType>, val startedAtMs: Long) {
    private val turnedOn = mutableSetOf<AddressType>()

    /** Those that wait for the end of the look. */
    @Volatile
    var types = types
        private set

    @Volatile
    var isLoaded = false

    /** How often one of them could not be loaded. */
    var failures = 0

    /** A type could not be loaded, so the look stays owed whatever the others give. */
    @Volatile
    var hasGivenUp = false
        private set

    @Synchronized
    fun giveUp(done: Set<AddressType>) {
        types = types - done
        hasGivenUp = true
        isLoaded = true
    }

    /** Whether [type] is there for the look alone. */
    @Synchronized
    fun isOnlyLookedAt(type: AddressType): Boolean = type in types && type !in turnedOn

    @Synchronized
    fun turnOn(type: AddressType) {
        if (type in types) turnedOn += type
    }

    /** False when the look does not ask for [type]. */
    @Synchronized
    fun turnOff(type: AddressType): Boolean {
        turnedOn -= type
        return type in types
    }
}

/**
 * The calls of one open wallet that use the network, so that a sync never waits for a scan. bitkit-core lets the one
 * wait for the other, and a scan can take minutes. Each is over when bitkit-core's call has ended. On the wallet and
 * not on the service: after a stop a scan ends only at its next request, and the next wallet does not wait for that.
 */
private class OnchainNetworkCalls {
    private var syncs = 0
    private var scan: Job? = null
    private var isServerChanging = false
    private var isClosed = false

    @Synchronized
    fun beginSync(): Boolean {
        if (scan != null) return false
        syncs++
        return true
    }

    @Synchronized
    fun endSync() {
        syncs--
    }

    @Synchronized
    fun beginScan(job: Job): Boolean {
        if (isClosed || scan != null || syncs > 0 || isServerChanging) return false
        scan = job
        return true
    }

    @Synchronized
    fun endScan() {
        scan = null
    }

    /** A change to another server is never refused: it ends the scan. */
    @Synchronized
    fun beginServerChange(isSameServer: Boolean): Boolean {
        if (isSameServer && scan != null) return false
        isServerChanging = true
        return true
    }

    @Synchronized
    fun endServerChange() {
        isServerChanging = false
    }

    /** The wallet was stopped: the scan ends for the caller that waits, and no other one starts. */
    @Synchronized
    fun close() {
        isClosed = true
        scan?.cancel()
    }
}

/** How a sync of bitkit-core ended, and the accounts behind whose new payments it did not look. */
private class CoreSync(
    val result: Result<OnchainSyncResult>,
    val moved: Set<OnchainAccount> = emptySet(),
)

/** What was so when a sync began, and what it can say afterwards rests on. */
private class ViewBeforeSync(
    val looksComplete: Boolean,
    val floorRaises: Int,
    val atFloor: Map<OnchainAccount, Int>,
    val early: List<OnchainAccount>,
)

/** The same for a full scan. */
private class ViewBeforeScan(
    val changes: Map<OnchainAccount, Int>,
    val belowFloor: Set<OnchainAccount>,
    val atFloor: Map<OnchainAccount, Int>,
)

private class OpenedStore(
    val wallet: OnchainWalletInterface,
    val replacedCorruptStore: Boolean,
    val accountsLeftOut: Boolean,
)

/** Not a data class: it holds the mnemonic and the xpubs, which must not reach a log through `toString`. */
private class OpenRequest(
    val walletIndex: Int,
    val mnemonic: String,
    val passphrase: String?,
    /** The created mark is of this seed: no address of it was handed out on this installation. */
    val isCreatedHere: Boolean,
    val config: OnchainWalletConfig,
    val accounts: List<Pair<String, OnchainWalletAccountConfig>>,
    val unsupportedAccounts: List<OnchainAccountLoadFailure>,
    val accountStoreError: Throwable?,
    val electrumUrl: String,
    val storagePath: String,
)

/** The account 0 part of the config. Unconfirmed payments of others count as spendable, as in ldk-node. */
internal fun onchainWalletConfig(settings: SettingsData): OnchainWalletConfig {
    val primary = settings.selectedAddressType.toAddressType() ?: DEFAULT_ADDRESS_TYPE
    val monitored = settings.withRequiredNativeSegwitMonitoring().addressTypesToMonitor
        .mapNotNull { it.toAddressType() }
        .filter { it != primary }
        .distinct()
    return OnchainWalletConfig(
        addressType = primary.toOnchainAddressType(),
        addressTypesToMonitor = monitored.map { it.toOnchainAddressType() },
        onchainWalletAccounts = emptyList(),
        includeUntrustedPendingInSpendable = true,
    )
}

internal fun enabledWatchOnlyAccounts(
    records: List<WatchOnlyAccountRecord>,
    walletIndex: Int,
): List<WatchOnlyAccountRecord> = records
    .filter { it.walletIndex == walletIndex && it.isTrackingEnabled }
    .filter {
        it.setupState == WatchOnlyAccountSetupState.Active || it.setupState == WatchOnlyAccountSetupState.Authorizing
    }

/** The watch-only accounts of [records] this wallet can load. */
internal fun trackedWatchOnlyAccounts(
    records: List<WatchOnlyAccountRecord>,
    walletIndex: Int,
): Map<OnchainAccount, WatchOnlyAccountRecord> = enabledWatchOnlyAccounts(records, walletIndex)
    .filter { it.addressType == WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE && it.accountIndex > 0 }
    .associateBy { OnchainAccount(AddressType.P2WPKH, it.accountIndex.toUInt()) }

internal fun AddressType.toOnchainAddressType(): OnchainAddressType = when (this) {
    AddressType.P2PKH -> OnchainAddressType.LEGACY
    AddressType.P2SH -> OnchainAddressType.NESTED_SEGWIT
    AddressType.P2WPKH -> OnchainAddressType.NATIVE_SEGWIT
    AddressType.P2TR -> OnchainAddressType.TAPROOT
    else -> throw AppError("Unsupported address type '$this'")
}

internal fun OnchainAddressType.toBitkitAddressType(): AddressType = when (this) {
    OnchainAddressType.LEGACY -> AddressType.P2PKH
    OnchainAddressType.NESTED_SEGWIT -> AddressType.P2SH
    OnchainAddressType.NATIVE_SEGWIT -> AddressType.P2WPKH
    OnchainAddressType.TAPROOT -> AddressType.P2TR
}

private fun Throwable.mayComeFromAnAccount(): Boolean = this is OnchainWalletException &&
    this !is OnchainWalletException.StoreCorrupt &&
    this !is OnchainWalletException.InvalidMnemonic &&
    this !is OnchainWalletException.InvalidServerUrl

private fun OnchainKeychain.toKeychainKind(): OnchainKeychainKind = when (this) {
    OnchainKeychain.RECEIVE -> OnchainKeychainKind.EXTERNAL
    OnchainKeychain.CHANGE -> OnchainKeychainKind.INTERNAL
}

private fun OnchainAddressInfo.toOnchainAddress() = OnchainAddress(
    address = address,
    index = index,
    keychain = when (keychain) {
        OnchainKeychainKind.EXTERNAL -> OnchainKeychain.RECEIVE
        OnchainKeychainKind.INTERNAL -> OnchainKeychain.CHANGE
    },
)

private fun OnchainWalletUtxo.toOnchainUtxo() = OnchainUtxo(OnchainOutpoint(txid, vout), valueSats, isConfirmed)

private fun OnchainOutpoint.toCoreOutPoint() = OnchainOutPoint(txid, vout)

private fun OnchainCoinSelection.toCoreAlgorithm(): OnchainCoinSelectionAlgorithm = when (this) {
    OnchainCoinSelection.BRANCH_AND_BOUND -> OnchainCoinSelectionAlgorithm.BRANCH_AND_BOUND
    OnchainCoinSelection.LARGEST_FIRST -> OnchainCoinSelectionAlgorithm.LARGEST_FIRST
    OnchainCoinSelection.OLDEST_FIRST -> OnchainCoinSelectionAlgorithm.OLDEST_FIRST
    OnchainCoinSelection.SINGLE_RANDOM_DRAW -> OnchainCoinSelectionAlgorithm.SINGLE_RANDOM_DRAW
}

/** bitkit-core takes sat per 1000 weight units. A rate too high for a ULong saturates, and bitkit-core refuses it. */
internal fun ULong.toFeeRate() = OnchainFeeRate(safe() * SAT_PER_KWU_PER_SAT_PER_VBYTE.safe())

internal fun OnchainFeeRate.toSatsPerVByteCeil(): ULong =
    (satPerKwu.safe() + (SAT_PER_KWU_PER_SAT_PER_VBYTE - 1uL).safe()) / SAT_PER_KWU_PER_SAT_PER_VBYTE

private const val SAT_PER_KWU_PER_SAT_PER_VBYTE = 250uL
