package to.bitkit.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.dataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import to.bitkit.data.serializers.WatchLinkSerializer
import to.bitkit.wearlink.Handshake
import to.bitkit.wearlink.LinkGuards
import to.bitkit.wearlink.LinkRecord
import to.bitkit.wearlink.LinkRecordStore
import to.bitkit.wearlink.OpenSend
import to.bitkit.wearlink.PeerInvoice
import to.bitkit.wearlink.QuickPayDoc
import to.bitkit.wearlink.ThrottleState
import to.bitkit.wearlink.ThrottleStore
import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Singleton

private val Context.watchLinkDataStore: DataStore<WatchLinkData> by dataStore(
    fileName = "watch_link.json",
    serializer = WatchLinkSerializer,
)

/**
 * What the paired watch last told the phone for the shared guards: its unexpired invoices, its QuickPay count and
 * its open sends. They are kept apart from the phone's own state, so nothing the watch says displaces it, and they
 * hold only while a pairing exists. Whatever feeds these, the link today, the guards read them the same way.
 * `docs/wear.md`, Pairing › Shared guards.
 */
interface WatchGuardState {
    /** Whether [paymentHash], in hex of either case, is an invoice the watch created that is unexpired at [now]. */
    suspend fun hasWatchInvoice(paymentHash: String, now: Long): Boolean

    /** The watch's last QuickPay count, or null without a paired watch or before its first count. */
    suspend fun watchQuickPay(): QuickPayDoc?

    /** Whether a watch is paired, so a missing count is one that has not arrived rather than no watch at all. */
    suspend fun isWatchPaired(): Boolean

    /** The watch's open sends as it last listed them. */
    suspend fun watchSends(): List<OpenSend>
}

/**
 * The phone's note of its paired watch, this install's random id for pairings, the count of seed transfers that
 * were started and not finished, what the watch last said for the shared guards ([WatchGuardState]) and the watches
 * already offered to pair. It belongs to the install and is in no backup: the link keys are in the Keystore and
 * cannot be restored, so a restored phone pairs again. Nothing here is secret.
 */
@Singleton
class WatchLinkStore internal constructor(
    private val store: DataStore<WatchLinkData>,
) : LinkRecordStore, WatchGuardState {
    companion object {
        /** How many watches offered to pair are remembered; the oldest is forgotten first. */
        const val PAIR_PROMPTS_KEPT = 10
    }

    @Inject
    constructor(@ApplicationContext context: Context) : this(context.watchLinkDataStore)

    override val record: Flow<LinkRecord?> = store.data.map { it.record }.distinctUntilChanged()

    /** The watch's last QuickPay count as it changes, or null without a paired watch or before its first count. */
    val watchQuickPayUpdates: Flow<QuickPayDoc?> =
        store.data.map { data -> data.watchQuickPay?.takeIf { data.record != null } }.distinctUntilChanged()

    override suspend fun load(): LinkRecord? = store.data.first().record

    override suspend fun update(transform: (LinkRecord?) -> LinkRecord?): LinkRecord? =
        store.updateData { it.copy(record = transform(it.record)) }.record

    /** The count of unfinished seed transfers, kept across restarts so a restart does not clear it. */
    val throttle: ThrottleStore = object : ThrottleStore {
        override suspend fun load(): ThrottleState = store.data.first().let {
            ThrottleState(it.transferAttempts, it.transferLockedUntilMs)
        }

        override suspend fun save(state: ThrottleState) {
            store.updateData {
                it.copy(transferAttempts = state.attempts, transferLockedUntilMs = state.lockedUntilMs)
            }
        }
    }

    override suspend fun hasWatchInvoice(paymentHash: String, now: Long): Boolean =
        paired()?.watchInvoices?.get(paymentHash.lowercase())?.let { it > now } == true

    override suspend fun watchQuickPay(): QuickPayDoc? = paired()?.watchQuickPay

    override suspend fun watchSends(): List<OpenSend> = paired()?.watchSends.orEmpty()

    override suspend fun isWatchPaired(): Boolean = paired() != null

    /** Replaces the watch's invoices with [invoices], leaving out the ones expired at [now]. */
    suspend fun setWatchInvoices(invoices: List<PeerInvoice>, now: Long) {
        val unexpired = invoices.filter { it.expiresAtSecs > now }
            .associate { it.paymentHash.lowercase() to it.expiresAtSecs }
        store.updateData { it.copy(watchInvoices = unexpired) }
    }

    suspend fun setWatchQuickPay(quickPay: QuickPayDoc) {
        store.updateData { it.copy(watchQuickPay = quickPay) }
    }

    /** Replaces the watch's open sends with [sends], each one already known keeping its earlier start. */
    suspend fun setWatchSends(sends: List<OpenSend>) {
        store.updateData { it.copy(watchSends = LinkGuards.keptStarts(sends, it.watchSends)) }
    }

    /** Drops the watch's invoices, count and open sends, as when the pairing ends. */
    suspend fun clearWatchGuards() {
        store.updateData { it.copy(watchInvoices = emptyMap(), watchQuickPay = null, watchSends = emptyList()) }
    }

    /** The node ids of the watches the prompt to pair was shown for, oldest first. */
    suspend fun pairPromptNodeIds(): List<String> = store.data.first().pairPromptNodeIds

    /** Notes that the prompt to pair was shown for the watch [nodeId], so it is not shown for it again. */
    suspend fun notePairPrompt(nodeId: String) {
        store.updateData {
            it.copy(pairPromptNodeIds = (it.pairPromptNodeIds - nodeId + nodeId).takeLast(PAIR_PROMPTS_KEPT))
        }
    }

    /** Forgets the watches the prompt to pair was shown for, as when the phone's wallet is wiped. */
    suspend fun clearPairPrompts() {
        store.updateData { it.copy(pairPromptNodeIds = emptyList()) }
    }

    private suspend fun paired(): WatchLinkData? = store.data.first().takeIf { it.record != null }

    /** This install's id for pairings, made at first use. */
    @OptIn(ExperimentalStdlibApi::class)
    suspend fun installId(): ByteArray = store.updateData {
        if (it.installId != null) return@updateData it
        it.copy(installId = ByteArray(Handshake.ID_BYTES).also(SecureRandom()::nextBytes).toHexString())
    }.installId.orEmpty().hexToByteArray()
}

@Serializable
data class WatchLinkData(
    val record: LinkRecord? = null,
    val installId: String? = null,
    val transferAttempts: Int = 0,
    val transferLockedUntilMs: Long = 0,
    val watchInvoices: Map<String, Long> = emptyMap(),
    val watchQuickPay: QuickPayDoc? = null,
    val watchSends: List<OpenSend> = emptyList(),
    val pairPromptNodeIds: List<String> = emptyList(),
)
