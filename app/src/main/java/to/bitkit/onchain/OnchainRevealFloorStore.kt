package to.bitkit.onchain

import android.content.Context
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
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

/** One DataStore per file and process, also when Hilt builds this store again, as it does for each device test. */
private object OnchainRevealFloorFile {
    @Volatile
    private var store: DataStore<OnchainRevealFloorData>? = null

    fun store(context: Context): DataStore<OnchainRevealFloorData> = store ?: synchronized(this) {
        store ?: DataStoreFactory.create(
            serializer = OnchainRevealFloorSerializer,
            // A file that cannot be read starts again empty. A wallet store found without its record then counts as
            // a wallet whose floors were lost, see [OnchainWalletService].
            corruptionHandler = ReplaceFileCorruptionHandler {
                Logger.error("Replaced unreadable reveal floors", it, context = TAG)
                OnchainRevealFloorData()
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

    /** The record of [walletIndex], or null when the app never opened that wallet or has wiped it. */
    suspend fun load(walletIndex: Int): OnchainWalletFloors? = store.data.first().wallets[walletIndex.toString()]

    /** Replaces the record of [walletIndex] in one write and returns the new one. Null removes the record. */
    suspend fun update(
        walletIndex: Int,
        transform: (OnchainWalletFloors?) -> OnchainWalletFloors?,
    ): OnchainWalletFloors? {
        val key = walletIndex.toString()
        return store.updateData { data ->
            val next = transform(data.wallets[key])
            data.copy(wallets = if (next == null) data.wallets - key else data.wallets + (key to next))
        }.wallets[key]
    }
}

/** Records by wallet index. */
@Serializable
data class OnchainRevealFloorData(val wallets: Map<String, OnchainWalletFloors> = emptyMap())

/**
 * @property floors The highest receive index handed out per account, by address type and account index. An account
 * without one handed out nothing.
 * @property isStoreCreated The wallet store was created. When this is set and the store is missing, the store was lost.
 * @property requiredGap Set for good once the seed was used before this store existed or a store of it was lost: the
 * stop gap a full scan needs before an account hands out an address. It only goes up, and only a wipe removes it.
 * @property scanned The accounts a full scan with at least [requiredGap] has covered. Without a [requiredGap] no
 * account needs a scan and this is not read.
 * @property requestedGap What the caller of an open asked [requiredGap] to be, kept from before the open until the
 * record is known to be of the wallet that opened.
 * @property isComplete False when floors were lost before, so [floors] may be lower than what was handed out.
 * @property walletTag Names the seed and network the record belongs to, see [OnchainWalletService]. A record of
 * another wallet, left by a wipe that did not finish, is dropped and not applied.
 */
@Serializable
data class OnchainWalletFloors(
    val floors: Map<String, UInt> = emptyMap(),
    val isStoreCreated: Boolean = false,
    val requiredGap: UInt? = null,
    val scanned: Set<String> = emptySet(),
    val requestedGap: UInt? = null,
    val isComplete: Boolean = true,
    val walletTag: String? = null,
) {
    /**
     * Any trace of a store: one was created, or the record holds what only a wallet with a store writes. A record
     * that was unreadable in part can lack [isStoreCreated].
     */
    val hadStore: Boolean get() = isStoreCreated || walletTag != null || floors.isNotEmpty() || !isComplete

    fun floorOf(account: OnchainAccount): UInt? = floors[account.floorKey()]

    /** What is left of this record once its store is lost: no account was scanned, and [stopGap] is required. */
    fun withLostStore(stopGap: UInt): OnchainWalletFloors =
        copy(isStoreCreated = true, scanned = emptySet()).requireGap(stopGap)

    /** A floor never goes down. */
    fun raise(account: OnchainAccount, index: UInt): OnchainWalletFloors {
        val key = account.floorKey()
        val current = floors[key]
        if (current != null && current >= index) return this
        return copy(floors = floors + (key to index))
    }

    /** The required gap never shrinks. A wider one than before was covered by no scan so far. */
    fun requireGap(stopGap: UInt): OnchainWalletFloors {
        val required = requiredGap
        return if (required != null && required >= stopGap) this else copy(requiredGap = stopGap, scanned = emptySet())
    }

    fun requestGap(stopGap: UInt?): OnchainWalletFloors =
        if (stopGap == null) this else copy(requestedGap = maxOf(requestedGap ?: 0u, stopGap))

    /** True while [account] must not hand out an address. */
    fun isScanOwed(account: OnchainAccount): Boolean = requiredGap != null && account.floorKey() !in scanned

    /** No scan so far says anything about [account]. */
    fun unscanned(account: OnchainAccount): OnchainWalletFloors = copy(scanned = scanned - account.floorKey())

    /** Records a full scan of [accounts] that succeeded with [stopGap]. Too small a scan changes nothing. */
    fun scanned(stopGap: UInt, accounts: Collection<OnchainAccount>): OnchainWalletFloors {
        val required = requiredGap ?: return this
        return if (stopGap >= required) copy(scanned = scanned + accounts.map { it.floorKey() }) else this
    }
}

/** The record of a store whose own record is gone: every floor is lost, and every account owes a scan. */
fun lostOnchainWalletFloors(stopGap: UInt): OnchainWalletFloors =
    OnchainWalletFloors(isComplete = false).withLostStore(stopGap)

private fun OnchainAccount.floorKey(): String {
    require(addressType in ALL_ADDRESS_TYPES) { "Unsupported address type '$addressType'" }
    return "${addressType.toSettingsString()}:$accountIndex"
}

internal object OnchainRevealFloorSerializer : Serializer<OnchainRevealFloorData> {
    override val defaultValue = OnchainRevealFloorData()

    override suspend fun readFrom(input: InputStream): OnchainRevealFloorData = try {
        json.decodeFromString(input.readBytes().decodeToString())
    } catch (error: SerializationException) {
        throw CorruptionException("Failed to deserialize reveal floors", error)
    }

    override suspend fun writeTo(t: OnchainRevealFloorData, output: OutputStream) {
        output.write(json.encodeToString(t).encodeToByteArray())
    }
}
