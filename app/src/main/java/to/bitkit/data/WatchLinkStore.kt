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
import to.bitkit.wearlink.LinkRecord
import to.bitkit.wearlink.LinkRecordStore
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
 * The phone's note of its paired watch, this install's random id for pairings, and the count of seed transfers that
 * were started and not finished. It belongs to the install and is in no backup: the link keys are in the Keystore
 * and cannot be restored, so a restored phone pairs again. Nothing here is secret.
 */
@Singleton
class WatchLinkStore internal constructor(
    private val store: DataStore<WatchLinkData>,
) : LinkRecordStore {
    @Inject
    constructor(@ApplicationContext context: Context) : this(context.watchLinkDataStore)

    override val record: Flow<LinkRecord?> = store.data.map { it.record }.distinctUntilChanged()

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
)
