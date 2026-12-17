package to.bitkit.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.dataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import to.bitkit.data.serializers.HwWalletDataSerializer
import to.bitkit.di.IoDispatcher
import to.bitkit.models.HwWalletVendor
import to.bitkit.models.KnownDevice
import to.bitkit.models.jadeFundingWalletId
import javax.inject.Inject
import javax.inject.Singleton

private val Context.hwWalletDataStore: DataStore<HwWalletData> by dataStore(
    fileName = "trezor_device.json",
    serializer = HwWalletDataSerializer
)

@Singleton
class HwWalletStore @Inject constructor(
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    private val store = context.hwWalletDataStore

    val data: Flow<HwWalletData> = store.data

    /** @param vendor when given, only that vendor's entries are returned. */
    suspend fun loadKnownDevices(vendor: HwWalletVendor? = null): List<KnownDevice> = withContext(ioDispatcher) {
        store.data.first().knownDevices.filter { vendor == null || it.vendor == vendor }
    }

    /**
     * @param pendingName a pending-name change to apply in the same write, or null to leave them alone.
     * Splitting the two would publish a device list without its matching name change, which restarts a
     * watcher for a wallet already being removed and can leave a name in both places or in neither.
     * @param vendor when given, [devices] replaces only that vendor's entries and the other vendors'
     * entries are kept, so each vendor repo can write its own view without dropping the others'.
     */
    suspend fun saveKnownDevices(
        devices: List<KnownDevice>,
        pendingName: PendingNameUpdate? = null,
        vendor: HwWalletVendor? = null,
    ) = saveKnownDevicesMarkingDropped(devices, pendingName, vendor, droppedJadeWalletId = null)

    /**
     * [saveKnownDevices] that also marks [droppedJadeWalletId], a Jade wallet removed without keeping its data, in the
     * same write that forgets its entries: a removal that loses the mark then fails instead of reporting success.
     * [droppedNameIds] are names kept under the wallet's other ids, dropped in that same write. The mark stays until a
     * wired connect has dropped the older data ([clearDroppedJadeWalletId]): one that failed tries again on the next.
     */
    suspend fun saveKnownDevicesMarkingDropped(
        devices: List<KnownDevice>,
        pendingName: PendingNameUpdate?,
        vendor: HwWalletVendor?,
        droppedJadeWalletId: String?,
        droppedNameIds: Set<String> = emptySet(),
    ) = withContext(ioDispatcher) {
        val dropped = listOfNotNull(droppedJadeWalletId?.takeIf { it.isNotBlank() })
        store.updateData { data ->
            val kept = if (vendor == null) emptyList() else data.knownDevices.filter { it.vendor != vendor }
            data.copy(
                knownDevices = kept + devices,
                pendingNames = (pendingName?.applyTo(data.pendingNames) ?: data.pendingNames) - droppedNameIds,
                droppedJadeWalletIds = data.droppedJadeWalletIds + dropped,
            )
        }
        Unit
    }

    suspend fun loadPendingNames(): Map<String, String> = withContext(ioDispatcher) {
        store.data.first().pendingNames
    }

    /** Stores the name of a wallet with no device entry, or drops it when [name] is null. */
    suspend fun setPendingName(walletId: String, name: String?) = withContext(ioDispatcher) {
        if (walletId.isBlank()) return@withContext
        store.updateData { data ->
            val pendingNames = when {
                name.isNullOrBlank() -> data.pendingNames - walletId
                else -> data.pendingNames + (walletId to name)
            }
            data.copy(pendingNames = pendingNames)
        }
        Unit
    }

    suspend fun loadDroppedJadeWalletIds(): Set<String> = withContext(ioDispatcher) {
        store.data.first().droppedJadeWalletIds
    }

    /** Forgets the mark of [walletId] once its wired connect dropped what was kept under its older ids. */
    suspend fun clearDroppedJadeWalletId(walletId: String) = withContext(ioDispatcher) {
        // Its held copy goes too, so backups stop carrying it.
        store.updateData {
            it.copy(
                droppedJadeWalletIds = it.droppedJadeWalletIds - walletId,
                pairedDroppedJadeWalletIds = it.pairedDroppedJadeWalletIds - walletId,
            )
        }
        Unit
    }

    suspend fun loadBackedUpDroppedJadeWalletIds(): Set<String> = withContext(ioDispatcher) {
        store.data.first().backedUpDroppedJadeWalletIds()
    }

    /**
     * Adds marks from a backup to this install's, so a restore on a fresh install honours a removal made before it.
     * A mark for a wallet paired here, under either of its ids, is held for the next backup instead of applied:
     * another device's removal must not drop what this pairing still holds.
     */
    suspend fun restoreDroppedJadeWalletIds(walletIds: List<String>) = withContext(ioDispatcher) {
        val added = walletIds.filter { it.isNotBlank() }.toSet()
        if (added.isEmpty()) return@withContext
        store.updateData { data ->
            val paired = data.knownDevices.flatMap { device ->
                listOfNotNull(device.walletId, jadeFundingWalletId(device.xpubs, device.vendor))
            }.toSet()
            val (held, applied) = added.partition { it in paired }
            data.copy(
                droppedJadeWalletIds = data.droppedJadeWalletIds + applied,
                pairedDroppedJadeWalletIds = data.pairedDroppedJadeWalletIds + held,
            )
        }
        Unit
    }

    suspend fun backupSnapshot(): Map<String, String> = withContext(ioDispatcher) {
        store.data.first().hwWalletNames()
    }

    /**
     * Merges backed up names into the pending ones, so they are adopted the next time each wallet is
     * paired. Names already held locally win: they were set on this device after the backup was written.
     *
     * Never clears: an envelope without names predates this field, and must not drop what is stored.
     */
    suspend fun restoreNames(names: Map<String, String>) = withContext(ioDispatcher) {
        if (names.isEmpty()) return@withContext
        store.updateData { it.copy(pendingNames = names + it.pendingNames) }
        Unit
    }

    suspend fun reset() = withContext(ioDispatcher) {
        store.updateData { HwWalletData() }
        Unit
    }
}

/** A pending-name change applied together with a device list write; a null [name] drops the entry. */
data class PendingNameUpdate(
    val walletId: String,
    val name: String?,
) {
    fun applyTo(pendingNames: Map<String, String>): Map<String, String> = when {
        walletId.isBlank() -> pendingNames
        name.isNullOrBlank() -> pendingNames - walletId
        else -> pendingNames + (walletId to name)
    }
}

@Serializable
data class HwWalletData(
    val knownDevices: List<KnownDevice> = emptyList(),
    /**
     * Names of wallets with no [KnownDevice] entry, keyed by wallet id: restored from a backup before
     * the device was paired again, or kept when the wallet was removed. Pairing consumes an entry into
     * the device's own `customLabel`.
     */
    val pendingNames: Map<String, String> = emptyMap(),
    /**
     * Native segwit ids of Jade wallets removed without keeping their data at least once. An older version may
     * have kept that data under the Jade's all-accounts id, which a QR export cannot name: the next wired connect,
     * which can, drops it instead of adopting it.
     */
    val droppedJadeWalletIds: Set<String> = emptySet(),
    /**
     * Marks restored from a backup, or merged from another device's copy, while that wallet was paired here. Backed up
     * with [droppedJadeWalletIds], so the removal survives this install's next upload, but never applied here: this
     * pairing still holds the wallet's data.
     */
    val pairedDroppedJadeWalletIds: Set<String> = emptySet(),
)

/** Every dropped-Jade mark a backup carries: the ones applied here and the ones held for a wallet paired here. */
fun HwWalletData.backedUpDroppedJadeWalletIds(): Set<String> = droppedJadeWalletIds + pairedDroppedJadeWalletIds

/**
 * Every hardware wallet name this wallet knows, keyed by wallet id: the name of each paired wallet,
 * overlaid on the pending ones. A paired name wins because it is what the user currently sees.
 *
 * Entries without a wallet id are skipped. Only a device stored before any account key was captured
 * has none, and such an entry is filtered out of the wallet list, so it can never have been named.
 */
internal fun HwWalletData.hwWalletNames(): Map<String, String> =
    pendingNames + knownDevices.mapNotNull { device ->
        val walletId = device.walletId.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val name = device.customLabel?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        walletId to name
    }
