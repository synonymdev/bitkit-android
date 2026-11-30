package to.bitkit.wear.link

import android.content.Context
import android.net.Uri
import com.google.android.gms.tasks.Task
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.suspendCancellableCoroutine
import to.bitkit.wearlink.LinkError
import to.bitkit.wearlink.LinkNode
import to.bitkit.wearlink.LinkPacket
import to.bitkit.wearlink.LinkTransport
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * [LinkTransport] over the Wear Data Layer, and the only file besides [LinkListenerService] that names its classes.
 * One-shot messages go through `MessageClient`, which stores nothing; state documents, which the link has encrypted,
 * through `DataClient`, which delivers the latest after a reconnect. The Data Layer only connects apps with the same
 * application id and signing certificate. What arrives comes in through [LinkListenerService].
 */
@Singleton
class DataLayerTransport @Inject constructor(
    @ApplicationContext private val context: Context,
) : LinkTransport {
    companion object {
        /** The capability the phone app declares in its `wear.xml`. */
        const val PHONE_CAPABILITY = "bitkit_phone_v1"
        private const val WEAR_SCHEME = "wear"
    }

    private val nodeClient by lazy { Wearable.getNodeClient(context) }
    private val capabilityClient by lazy { Wearable.getCapabilityClient(context) }
    private val messageClient by lazy { Wearable.getMessageClient(context) }
    private val dataClient by lazy { Wearable.getDataClient(context) }

    @Volatile
    private var receiver: (suspend (LinkPacket) -> Unit)? = null

    override suspend fun nodes(): List<LinkNode> {
        val withApp = capabilityClient.getCapability(PHONE_CAPABILITY, CapabilityClient.FILTER_REACHABLE).await()
            .nodes.map { it.id }.toSet()
        return nodeClient.connectedNodes.await().map { LinkNode(it.id, it.displayName, it.isNearby, it.id in withApp) }
    }

    override suspend fun send(nodeId: String, path: String, payload: ByteArray) {
        runCatching { messageClient.sendMessage(nodeId, path, payload).await() }
            .getOrElse { throw LinkError.Unreachable(it) }
    }

    override suspend fun putState(path: String, payload: ByteArray) {
        val request = PutDataRequest.create(path).setData(payload).setUrgent()
        dataClient.putDataItem(request).await()
    }

    override suspend fun deleteState(path: String) {
        val uri = Uri.Builder().scheme(WEAR_SCHEME).path(path).build()
        dataClient.deleteDataItems(uri).await()
    }

    /** The watch opens nothing on the phone. */
    override suspend fun open(nodeId: String, uri: String) = throw LinkError.Unreachable()

    override fun attach(receiver: suspend (LinkPacket) -> Unit) {
        this.receiver = receiver
    }

    /** Hands [packet], which the listener service received, to the link. */
    suspend fun deliver(packet: LinkPacket) {
        receiver?.invoke(packet)
    }
}

/** Waits for a Play services task without a coroutines adapter library. */
internal suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { continuation ->
    addOnSuccessListener { continuation.resume(it) }
    addOnFailureListener { continuation.resumeWithException(it) }
    addOnCanceledListener { continuation.cancel() }
}
