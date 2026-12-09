package to.bitkit.watch

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.net.toUri
import androidx.wear.remote.interactions.RemoteActivityHelper
import com.google.android.gms.tasks.Task
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import to.bitkit.wearlink.LinkError
import to.bitkit.wearlink.LinkNode
import to.bitkit.wearlink.LinkPacket
import to.bitkit.wearlink.LinkTransport
import java.util.concurrent.Executor
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * [LinkTransport] over the Wear Data Layer, and the only file besides [WatchLinkListenerService] that names its
 * classes. One-shot messages go through `MessageClient`, which stores nothing: the handshake and the wallet seed
 * only ever travel there. State documents, which the link has encrypted, go through `DataClient`, which delivers the
 * latest after a reconnect. The Data Layer only connects apps with the same application id and signing certificate.
 * What arrives comes in through [WatchLinkListenerService].
 */
@Singleton
class WatchDataLayerTransport @Inject constructor(
    @ApplicationContext private val context: Context,
) : LinkTransport {
    companion object {
        /** The capability the watch app declares in its `wear.xml`. */
        const val WATCH_CAPABILITY = "bitkit_watch_v1"
        private const val WEAR_SCHEME = "wear"
    }

    private val nodeClient by lazy { Wearable.getNodeClient(context) }
    private val capabilityClient by lazy { Wearable.getCapabilityClient(context) }
    private val messageClient by lazy { Wearable.getMessageClient(context) }
    private val dataClient by lazy { Wearable.getDataClient(context) }
    private val remoteActivityHelper by lazy { RemoteActivityHelper(context) }

    @Volatile
    private var receiver: (suspend (LinkPacket) -> Unit)? = null

    override suspend fun nodes(): List<LinkNode> {
        val withApp = capabilityClient.getCapability(WATCH_CAPABILITY, CapabilityClient.FILTER_REACHABLE).await()
            .nodes.map { it.id }.toSet()
        return nodeClient.connectedNodes.await().map { LinkNode(it.id, it.displayName, it.isNearby, it.id in withApp) }
    }

    override val nodeChanges: Flow<Unit> = callbackFlow {
        val listener = CapabilityClient.OnCapabilityChangedListener { trySend(Unit) }
        val registration = capabilityClient.addListener(listener, WATCH_CAPABILITY)
        // A listener that cannot be registered ends the flow with its error, so its collector logs it. A registered
        // one is removed once its registration succeeds, which may be after the collection ended.
        registration.addOnFailureListener { close(it) }
        awaitClose {
            registration.addOnSuccessListener { capabilityClient.removeListener(listener, WATCH_CAPABILITY) }
        }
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

    /** Brings the watch app to the front with [uri]; a listener service on the watch may not start an activity. */
    override suspend fun open(nodeId: String, uri: String): Unit = suspendCancellableCoroutine { continuation ->
        val intent = Intent(Intent.ACTION_VIEW, uri.toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
        val future = remoteActivityHelper.startRemoteActivity(intent, nodeId)
        future.addListener(
            {
                runCatching { future.get() }
                    .onSuccess { continuation.resume(Unit) }
                    .onFailure { continuation.resumeWithException(LinkError.Unreachable(it)) }
            },
            DirectExecutor,
        )
    }

    override fun attach(receiver: suspend (LinkPacket) -> Unit) {
        this.receiver = receiver
    }

    /** Hands [packet], which the listener service received, to the link. */
    suspend fun deliver(packet: LinkPacket) {
        receiver?.invoke(packet)
    }

    private object DirectExecutor : Executor {
        override fun execute(command: Runnable) = command.run()
    }
}

/** Waits for a Play services task without a coroutines adapter library. */
internal suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { continuation ->
    addOnSuccessListener { continuation.resume(it) }
    addOnFailureListener { continuation.resumeWithException(it) }
    addOnCanceledListener { continuation.cancel() }
}
