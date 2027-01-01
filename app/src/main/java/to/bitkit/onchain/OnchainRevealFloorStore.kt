package to.bitkit.onchain

import android.content.Context
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import com.synonym.bitkitcore.AddressType
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import to.bitkit.di.json
import to.bitkit.models.ALL_ADDRESS_TYPES
import to.bitkit.models.toSettingsString
import to.bitkit.utils.Logger
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "OnchainRevealFloorStore"
private const val FILE_NAME = "onchain_reveal_floors.json"
private const val IMPORT_OWED_KEY = "importOwed"

/** One DataStore per file and process, also when Hilt builds this store again, as it does for each device test. */
private object OnchainRevealFloorFile {
    @Volatile
    private var store: DataStore<OnchainRevealFloorData>? = null

    fun store(context: Context): DataStore<OnchainRevealFloorData> = store ?: synchronized(this) {
        store ?: DataStoreFactory.create(
            serializer = OnchainRevealFloorSerializer,
            // A file that cannot be read starts again, marked: every wallet without a record in it lost one
            corruptionHandler = ReplaceFileCorruptionHandler {
                Logger.error("Replaced unreadable reveal floors: ${redacted(it)}", context = TAG)
                OnchainRevealFloorData(wasUnreadable = true)
            },
            // In the no-backup directory, like the wallet store: Android copies other app files to a new phone
            produceFile = { File(context.applicationContext.noBackupFilesDir, FILE_NAME) },
        ).also { store = it }
    }
}

/**
 * What the app has to know about each on-chain wallet when its store is gone, kept in a file outside that store: the
 * highest receive index handed out per account, whether a store was ever created, and whether a full scan is owed.
 *
 * The wallet store is the only other place that knows which addresses were handed out. After it is lost the wallet
 * reveals up to these floors again: otherwise it would hand the same addresses to another payer and stop looking for
 * payments to them.
 */
@Singleton
class OnchainRevealFloorStore internal constructor(
    private val store: DataStore<OnchainRevealFloorData>,
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(OnchainRevealFloorFile.store(context))

    /**
     * The record of [walletIndex], or null when the app never opened that wallet or has wiped it. A record that could
     * not be read comes back as [lostOnchainWalletFloors].
     */
    suspend fun load(walletIndex: Int): OnchainWalletFloors? = store.data.first().recordOf(walletIndex.toString())

    /** What the wallet backup holds of every record, each time some of it changed. */
    val backupChanges: Flow<*> = store.data
        .map { data -> data.wallets.mapValues { it.value.receiveIndexes() to it.value.paidReceiveIndexes() } }
        .distinctUntilChanged()

    /** Replaces the record of [walletIndex] in one write and returns the new one. Null removes the record. */
    suspend fun update(
        walletIndex: Int,
        transform: (OnchainWalletFloors?) -> OnchainWalletFloors?,
    ): OnchainWalletFloors? {
        val key = walletIndex.toString()
        var updated: OnchainWalletFloors? = null
        store.updateData { data ->
            val next = transform(data.recordOf(key))
            updated = next
            when {
                next != null -> data.copy(wallets = data.wallets + (key to next))
                // In a file that was unreadable a missing record means a lost one, so a removed one stays, empty
                data.wasUnreadable -> data.copy(wallets = data.wallets + (key to OnchainWalletFloors()))
                else -> data.copy(wallets = data.wallets - key)
            }
        }
        return updated
    }
}

/**
 * Records by wallet index.
 *
 * @property wasUnreadable The file could not be read once and started again. What it held is not known, so a wallet
 * without a record in [wallets] lost one.
 */
@Serializable
data class OnchainRevealFloorData(
    val wallets: Map<String, OnchainWalletFloors> = emptyMap(),
    val wasUnreadable: Boolean = false,
) {
    fun recordOf(key: String): OnchainWalletFloors? =
        wallets[key]?.withGapsInRange() ?: if (wasUnreadable) lostOnchainWalletFloors() else null
}

/** The stop gap required after anything was lost: the widest scan bitkit-core runs. */
const val ONCHAIN_RECOVERY_STOP_GAP = 1_000u

/**
 * How many new addresses an account of a restored wallet hands out before its scan: as many as the first sync asked
 * past the last known one.
 */
const val ONCHAIN_EARLY_ADDRESSES = 20u

/**
 * @property floors The highest receive index handed out per account, by address type and account index. An account
 * without one handed out nothing.
 * @property isStoreCreated The wallet store was created. When this is set and the store is missing, the store was lost.
 * @property requiredGap Set for good once the seed was used before this store existed or a store of it was lost: the
 * stop gap a full scan needs before an account hands out an address. It only goes up, and only a wipe removes it.
 * @property scanned The accounts a full scan with at least [requiredGap] has covered. Without a [requiredGap] no
 * account needs a scan and this is not read.
 * @property requestedGap What [requiredGap] is to be when the record turns out not to be of the wallet that opens: set
 * before each open to the widest gap, or to nothing for a wallet that was created here, and removed after it.
 * @property walletTag Names the seed and network the record belongs to, see [OnchainWalletService]. A record of
 * another wallet, left by a wipe that did not finish, is dropped and not applied.
 * @property importOwed Set for good once ldk-node may have run this seed: it was not created here for bitkit-core's
 * wallet, or the record was lost. ldk-node handed out addresses the new store knows nothing of, so the indexes it
 * revealed have to get into [floors]. Always comes with a [requiredGap]. Only a wipe removes it.
 * @property imported The accounts whose ldk-node indexes are in [floors], or were found to be none, or could not
 * become a floor and are left to the recovery scan. Without [importOwed] this is not read.
 * @property unlistedHidden The one look for unconfirmed activities the store does not list was taken, see
 * [OnchainEventPump.hideUnlisted]. A store with a [requiredGap] owes it once; a lost store owes it again.
 * @property nodeIndexCurrent The wallet was updated in place: ldk-node's files were here at the first open, without a
 * store or a record. No wallet but ldk-node had handed out addresses, so its index is the last one. A lost store ends
 * it.
 * @property restored The words of this wallet were used before they came here: the user entered them, or they were
 * imported from the React Native app. A lost store ends it.
 * @property nodeStarted ldk-node started here since the wallet was [restored]. Until it does, an index in VSS is one
 * that ldk-node stored elsewhere: afterwards it can be one this phone's node wrote over an empty store.
 * @property restoredTip The chain tip after the first sync of a [restored] wallet, see [historyUpTo]. A lost store ends
 * it.
 * @property syncedOnce One sync of the store succeeded, or the wallet owed nothing when it opened. A lost store ends
 * it.
 * @property completeOnce The store listed every coin of the wallet once: it owed nothing when it opened, or a sync that
 * began with every index of ldk-node revealed succeeded, or the last scan the loaded accounts owed did. Sends wait for
 * it. An account that is added later does not take it back; a lost store does.
 * @property indexed The accounts whose floor is the last index ldk-node handed out: any on a wallet with
 * [nodeIndexCurrent], and the main ones of a [restored] wallet whose index was read before [nodeStarted]. They hand
 * out the next one before their scan, see [mayHandOut]. A lost store ends it.
 * @property earlyAddresses How many addresses each account handed out before its scan. It limits those of a restored
 * wallet only, see [mayHandOut]. A lost store ends it.
 * @property syncOwed The main accounts whose floor rose to a known index that no sync has asked for since: one another
 * device reserved, ldk-node revealed or a caller asked for. They hand out no address until a sync or a full scan that
 * began at that floor succeeded. One is enough: it asks every revealed address, also behind a long unpaid stretch,
 * and the next 25. A lost store keeps it.
 * @property refusedIndex The accounts for which ldk-node stored an index no wallet reaches. The answer stays in VSS and
 * comes with every read, and the scan it takes back is owed once and not after each of them. A good answer ends it.
 * @property scanEventsUnread A scan that a [restored] wallet owed is recorded, and what it found was not read to its
 * end yet: it is from before the scan, also when the app died in between. Not written while it is false. A lost store
 * ends it.
 * @property unreadIndex The accounts for which the store of ldk-node had no answer and never will: they may have
 * handed out addresses. An answer ends it.
 * @property offTypesLooked The one look at the address types that are off was taken, see [isTypeLookOwed]. Written
 * last, so that a look the app died in is taken again. A lost store owes it again.
 * @property typesToTell The address types that look turns on, until the user was told.
 * @property backupIndexes The receive indexes a restored backup says were handed out, for the main accounts, until each
 * became a floor or was dropped. An account in it hands out no address.
 * @property backupIndexSyncs How many syncs since its scan left the index of an account in [backupIndexes] undecided.
 * A lost store ends it.
 * @property paidIndexes The highest receive index per main account that a transaction of this wallet pays.
 * @property paidLook A hash of the accounts and transactions of the last look for [paidIndexes] that read them all.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class OnchainWalletFloors(
    val floors: Map<String, UInt> = emptyMap(),
    val isStoreCreated: Boolean = false,
    val requiredGap: UInt? = null,
    val scanned: Set<String> = emptySet(),
    val requestedGap: UInt? = null,
    val walletTag: String? = null,
    val importOwed: Boolean = false,
    val imported: Set<String> = emptySet(),
    val unlistedHidden: Boolean = false,
    val nodeIndexCurrent: Boolean = false,
    val restored: Boolean = false,
    val nodeStarted: Boolean = false,
    val restoredTip: UInt? = null,
    val syncedOnce: Boolean = false,
    val completeOnce: Boolean = false,
    val indexed: Set<String> = emptySet(),
    val earlyAddresses: Map<String, UInt> = emptyMap(),
    val syncOwed: Set<String> = emptySet(),
    val refusedIndex: Set<String> = emptySet(),
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val scanEventsUnread: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val unreadIndex: Set<String> = emptySet(),
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val offTypesLooked: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val typesToTell: Set<String> = emptySet(),
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val backupIndexes: Map<String, UInt> = emptyMap(),
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val backupIndexSyncs: Map<String, Int> = emptyMap(),
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val paidIndexes: Map<String, UInt> = emptyMap(),
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val paidLook: String? = null,
) {
    fun floorOf(account: OnchainAccount): UInt? = floors[account.floorKey()]

    /** What is left of this record once its store is lost: no account was scanned, and the widest gap is required. */
    fun withLostStore(): OnchainWalletFloors = copy(
        isStoreCreated = true,
        scanned = emptySet(),
        unlistedHidden = false,
        nodeIndexCurrent = false,
        restored = false,
        nodeStarted = false,
        restoredTip = null,
        syncedOnce = false,
        completeOnce = false,
        indexed = emptySet(),
        earlyAddresses = emptyMap(),
        scanEventsUnread = false,
        offTypesLooked = false,
        backupIndexSyncs = emptyMap(),
    ).requireGap(ONCHAIN_RECOVERY_STOP_GAP)

    /** bitkit-core refuses a stop gap outside 1 to 1000, so a record with one could never be paid. */
    fun withGapsInRange(): OnchainWalletFloors {
        val required = requiredGap?.coerceIn(1u, ONCHAIN_RECOVERY_STOP_GAP)
        val requested = requestedGap?.coerceIn(1u, ONCHAIN_RECOVERY_STOP_GAP)
        return if (required == requiredGap && requested == requestedGap) {
            this
        } else {
            copy(requiredGap = required, requestedGap = requested)
        }
    }

    /** With each of [known] that is higher than the floor here. */
    fun withFloors(known: Map<String, UInt>): OnchainWalletFloors {
        val higher = known.filter { (key, index) -> (floors[key] ?: 0u) < index || key !in floors }
        return if (higher.isEmpty()) this else copy(floors = floors + higher)
    }

    /** A floor never goes down. */
    fun raise(account: OnchainAccount, index: UInt): OnchainWalletFloors {
        val key = account.floorKey()
        val current = floors[key]
        if (current != null && current >= index) return this
        return copy(floors = floors + (key to index))
    }

    /**
     * Addresses of [account] up to [index] may have been handed out elsewhere: a sync has to ask for them. What a scan
     * has covered stays covered. Nothing at or below the floor. For a main account, and for a watch-only one only when
     * the raise continues what is revealed.
     */
    fun reserved(account: OnchainAccount, index: UInt): OnchainWalletFloors {
        val raised = raise(account, index)
        return if (raised === this) this else raised.copy(syncOwed = syncOwed + account.floorKey())
    }

    /** True until a sync or a full scan has asked for every address of [account] up to its floor. */
    fun isSyncOwed(account: OnchainAccount): Boolean = account.floorKey() in syncOwed

    /** A sync or a full scan that began with [accounts] at their floors succeeded, and no floor of them rose since. */
    fun synced(accounts: Collection<OnchainAccount>): OnchainWalletFloors =
        if (syncOwed.isEmpty()) this else copy(syncOwed = syncOwed - accounts.map { it.floorKey() }.toSet())

    /** The required gap never shrinks. A wider one than before was covered by no scan so far. */
    fun requireGap(stopGap: UInt): OnchainWalletFloors {
        val required = requiredGap
        return if (required != null && required >= stopGap) this else copy(requiredGap = stopGap, scanned = emptySet())
    }

    /** True until the look for unlisted activities was taken, for a store of a seed that was used before. */
    fun isUnlistedOwed(): Boolean = requiredGap != null && !unlistedHidden

    /**
     * True until the address types that are off were looked at once, for a store of a seed that was used before:
     * released versions let a type go while a payment that spent its coins was unconfirmed.
     */
    fun isTypeLookOwed(): Boolean = requiredGap != null && !offTypesLooked

    /** Whether ldk-node handed out an address of [account], or may have. Index 0 is one address. */
    fun mayBeUsed(account: OnchainAccount): Boolean = account.floorKey().let {
        it in floors || it in refusedIndex || it in unreadIndex || it in backupIndexes || isImportOwed(account)
    }

    /**
     * The receive indexes of a restored backup, by address type. They are decided when the wallet is open. Only the
     * record that a restore starts with takes them, not one of a wallet that was opened already.
     */
    fun withBackupIndexes(indexes: Map<AddressType, UInt>): OnchainWalletFloors {
        if (!restored || isStoreCreated || walletTag != null) return this
        return copy(
            backupIndexes = indexes.mapKeys { OnchainAccount(it.key).floorKey() },
            backupIndexSyncs = emptyMap(),
        )
    }

    /** Whether it is not decided yet if the index the backup has for [account] becomes its floor. */
    fun isBackupIndexOpen(account: OnchainAccount): Boolean = account.floorKey() in backupIndexes

    /**
     * Whether the index of the backup for [account] asks for a sync by itself: the scan left it open, and no sync was
     * counted since. The later ones are the ordinary ones, so that what is missing gets time to come.
     */
    fun isBackupIndexSyncOwed(account: OnchainAccount): Boolean =
        isBackupIndexOpen(account) && !isScanOwed(account) && account.floorKey() !in backupIndexSyncs

    /** The index of the backup for [account] became its floor, or says nothing true. */
    fun withoutBackupIndex(account: OnchainAccount): OnchainWalletFloors = copy(
        backupIndexes = backupIndexes - account.floorKey(),
        backupIndexSyncs = backupIndexSyncs - account.floorKey(),
    )

    /** One more sync left the index of the backup for [account] undecided. At [limit] of them it is dropped. */
    fun backupIndexLeft(account: OnchainAccount, limit: Int): OnchainWalletFloors {
        val syncs = (backupIndexSyncs[account.floorKey()] ?: 0) + 1
        if (syncs >= limit) return withoutBackupIndex(account)
        return copy(backupIndexSyncs = backupIndexSyncs + (account.floorKey() to syncs))
    }

    /**
     * What a backup says was handed out: the floors of the main accounts. One of an earlier backup that is not decided
     * yet stays in it, so that a backup written before the scan does not lose it.
     */
    fun receiveIndexes(): Map<AddressType, UInt> = ALL_ADDRESS_TYPES.mapNotNull { type ->
        val key = OnchainAccount(type).floorKey()
        listOfNotNull(floors[key], backupIndexes[key]).maxOrNull()?.let { type to it }
    }.toMap()

    fun paidIndexOf(account: OnchainAccount): UInt? = paidIndexes[account.floorKey()]

    /** The receive address of [account] at [index] was paid. Never goes down. */
    fun paid(account: OnchainAccount, index: UInt): OnchainWalletFloors =
        copy(paidIndexes = paidIndexes + (account.floorKey() to maxOf(index, paidIndexOf(account) ?: 0u)))

    /** The highest receive index of each main account that received coins. */
    fun paidReceiveIndexes(): Map<AddressType, UInt> = ALL_ADDRESS_TYPES.mapNotNull { type ->
        paidIndexOf(OnchainAccount(type))?.let { type to it }
    }.toMap()

    /** True until a full scan with [requiredGap] has covered [account]. */
    fun isScanOwed(account: OnchainAccount): Boolean = requiredGap != null && account.floorKey() !in scanned

    /** No scan so far says anything about [account]. */
    fun unscanned(account: OnchainAccount): OnchainWalletFloors = copy(scanned = scanned - account.floorKey())

    /** Takes [unscanned] back for a raise that came to nothing, unless a wider scan than [stopGap] is required now. */
    fun scannedStill(account: OnchainAccount, stopGap: UInt?): OnchainWalletFloors =
        if (requiredGap == stopGap) copy(scanned = scanned + account.floorKey()) else this

    /**
     * A part of what ldk-node stored for [account] cannot be true, so what it handed out is not known: the widest scan
     * stands in for it, also where one was done. The same answer again changes nothing, unless it [isNews].
     */
    fun refused(account: OnchainAccount, isNews: Boolean): OnchainWalletFloors {
        val key = account.floorKey()
        val floors = requireGap(ONCHAIN_RECOVERY_STOP_GAP).unindexed(account)
        if (key in refusedIndex && !isNews) return floors
        return floors.unscanned(account).copy(refusedIndex = refusedIndex + key)
    }

    /** What ldk-node stored for [account] is good. */
    fun accepted(account: OnchainAccount): OnchainWalletFloors = copy(refusedIndex = refusedIndex - account.floorKey())

    /** True while what ldk-node handed out of [account] is not known. */
    fun isImportOwed(account: OnchainAccount): Boolean = importOwed && account.floorKey() !in imported

    /**
     * Whether the next address of [account] is one nobody got before: a scan has covered the account, or the last
     * index ldk-node handed out is known and only ldk-node had handed out any. In both cases a sync has asked for the
     * addresses up to the floor since the floor rose.
     *
     * On a restored wallet the index can be an old one: the wallet may have been used since on a phone that stores
     * none. So syncs that began after the index was read have to look behind it until one finds nothing new, see
     * [moved], which passes over the paid ones. The scan is waited for again after [ONCHAIN_EARLY_ADDRESSES]. With
     * [count] the question is about that many addresses at once.
     */
    fun mayHandOut(account: OnchainAccount, count: UInt = 1u): Boolean = when {
        isSyncOwed(account) || isBackupIndexOpen(account) -> false
        !isScanOwed(account) -> true
        account.floorKey() !in indexed -> false
        nodeIndexCurrent -> true
        else -> completeOnce && count <= ONCHAIN_EARLY_ADDRESSES - earlyAddressesOf(account)
    }

    /** [count] addresses of [account] are handed out. Only those before its scan are counted, see [mayHandOut]. */
    fun handedOut(account: OnchainAccount, count: UInt): OnchainWalletFloors =
        if (!isScanOwed(account)) {
            this
        } else {
            copy(earlyAddresses = earlyAddresses + (account.floorKey() to earlyAddressesOf(account) + count))
        }

    private fun earlyAddressesOf(account: OnchainAccount): UInt =
        (earlyAddresses[account.floorKey()] ?: 0u).coerceAtMost(ONCHAIN_EARLY_ADDRESSES)

    /**
     * The floor of [account] is what ldk-node stored. Says something only while that is the last index ldk-node handed
     * out. A watch-only account of a restored wallet waits for its scan: a raise of its floor owes no sync.
     */
    fun indexed(account: OnchainAccount): OnchainWalletFloors =
        if (nodeIndexCurrent || (restored && !nodeStarted && account.accountIndex == 0u)) {
            copy(indexed = indexed + account.floorKey())
        } else {
            this
        }

    /** A sync or a full scan ended at the chain tip [height]. Only the first one of a restored wallet counts. */
    fun reached(height: UInt): OnchainWalletFloors =
        if (restored && restoredTip == null) copy(restoredTip = height) else this

    /**
     * The block height up to which a confirmed payment was there before the wallet was restored, whatever finds it.
     * Every height until the first sync ended, null for a wallet that was not restored. Accepted: with a server behind
     * the tip at that sync, or a reorg around it, one notice can be wrong or missing. Balance and list stay right.
     */
    fun historyUpTo(): UInt? = if (restored) restoredTip ?: UInt.MAX_VALUE else null

    /**
     * True until full scans have covered every main one of the [loaded] accounts of a restored wallet: a scan that
     * ended well does not count for an account that changed meanwhile or could not be revealed. A payment without a
     * block that is found before can be an old one. After [unlistedHidden] a scan that is owed again does not count.
     */
    fun isRestoreScanOwed(loaded: Collection<OnchainAccount>): Boolean =
        restored && !unlistedHidden && loaded.any { it.accountIndex == 0u && isScanOwed(it) }

    /** What a read of events has to know of the restore. */
    fun restoreFacts(loaded: Collection<OnchainAccount>) =
        OnchainRestoreFacts(
            historyUpTo = historyUpTo(),
            isScanOwed = scanEventsUnread || isRestoreScanOwed(loaded),
        )

    /** An index that is read from here on says nothing about what a restored wallet handed out before. */
    fun withNodeStarted(): OnchainWalletFloors = if (restored) copy(nodeStarted = true) else this

    /** Whether [account] hands out addresses before its scan on a restored wallet, as far as it may. */
    fun isEarly(account: OnchainAccount): Boolean =
        !nodeIndexCurrent && isScanOwed(account) && account.floorKey() in indexed

    /**
     * A sync that asked only a fixed way past the last known addresses of [accounts] found new payments: more can be
     * behind them, so another one has to look before an address is handed out.
     */
    fun moved(accounts: Collection<OnchainAccount>): OnchainWalletFloors =
        copy(syncOwed = syncOwed + accounts.map { it.floorKey() })

    /** The last index ldk-node handed out of [account] is not known any more. */
    fun unindexed(account: OnchainAccount): OnchainWalletFloors = copy(indexed = indexed - account.floorKey())

    /** After a scan was recorded: the view is complete once none of the [loaded] accounts owes one. */
    fun completeWhenScanned(loaded: Collection<OnchainAccount>): OnchainWalletFloors =
        if (loaded.none(::isScanOwed)) copy(completeOnce = true) else this

    /** ldk-node may have run this seed. Accounts that were imported before stay so. */
    fun oweImport(): OnchainWalletFloors = copy(importOwed = true)

    /** What ldk-node revealed of [account] is in the floors, or is left to the scan the record owes. */
    fun imported(account: OnchainAccount): OnchainWalletFloors = copy(imported = imported + account.floorKey())

    /** The store of ldk-node has no answer for [account], or has one now. */
    fun unread(account: OnchainAccount, isUnread: Boolean): OnchainWalletFloors = copy(
        unreadIndex = if (isUnread) unreadIndex + account.floorKey() else unreadIndex - account.floorKey(),
    )

    /** Records a full scan of [accounts] that succeeded with [stopGap]. Too small a scan changes nothing. */
    fun scanned(stopGap: UInt, accounts: Collection<OnchainAccount>): OnchainWalletFloors {
        val required = requiredGap ?: return this
        return if (stopGap >= required) copy(scanned = scanned + accounts.map { it.floorKey() }) else this
    }
}

/**
 * The record of a store whose own record is gone: every floor is lost, every account owes a scan, and what ldk-node
 * handed out is read again, because the floors that held it are gone.
 */
fun lostOnchainWalletFloors(): OnchainWalletFloors = OnchainWalletFloors(importOwed = true).withLostStore()

internal fun OnchainAccount.floorKey(): String {
    require(addressType in ALL_ADDRESS_TYPES) { "Unsupported address type '$addressType'" }
    return "${addressType.toSettingsString()}:$accountIndex"
}

internal object OnchainRevealFloorSerializer : Serializer<OnchainRevealFloorData> {
    override val defaultValue = OnchainRevealFloorData()

    // One record that cannot be read does not take the records of the other wallets with it. A file whose content
    // cannot be read at all is reported as corrupt, so that it is replaced and marked. A read that fails says nothing
    // about the content: it is thrown and the file stays.
    override suspend fun readFrom(input: InputStream): OnchainRevealFloorData = try {
        val file = json.parseToJsonElement(input.readBytes().decodeToString()).jsonObject
        OnchainRevealFloorData(
            wallets = file["wallets"]?.jsonObject.orEmpty().mapValues { (_, record) ->
                runCatching { record.toWalletFloors() }.getOrElse { lostOnchainWalletFloors() }
            },
            wasUnreadable = file["wasUnreadable"]?.jsonPrimitive?.booleanOrNull ?: false,
        )
    } catch (error: IllegalArgumentException) {
        throw CorruptionException("Failed to deserialize reveal floors", error)
    }

    override suspend fun writeTo(t: OnchainRevealFloorData, output: OutputStream) {
        output.write(json.encodeToString(t).encodeToByteArray())
    }

    // A record from before the import existed that requires a gap is of a seed that was used before, so it owes
    // the import. Every record written since has the field.
    private fun JsonElement.toWalletFloors(): OnchainWalletFloors {
        val floors = json.decodeFromJsonElement<OnchainWalletFloors>(this)
        return if (IMPORT_OWED_KEY in jsonObject) floors else floors.copy(importOwed = floors.requiredGap != null)
    }
}
