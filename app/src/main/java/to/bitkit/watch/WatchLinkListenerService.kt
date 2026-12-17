package to.bitkit.watch

import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.runBlocking
import to.bitkit.repositories.WatchLinkRepo
import to.bitkit.wearlink.LinkPacket
import javax.inject.Inject

/**
 * Receives what the paired watch sends over the Data Layer, also while the app is closed. Play services binds it, so
 * it is exported; what it receives is trusted only as far as the link authenticates it. It only writes the link's own
 * store: it never starts the Lightning node or Spark. Each callback runs on the service's own background thread and
 * is handled to its end before it returns, since the process may be stopped right after.
 */
@AndroidEntryPoint
class WatchLinkListenerService : WearableListenerService() {
    /** Injected so the link is attached to the transport before anything is delivered. */
    @Inject
    lateinit var watchLinkRepo: WatchLinkRepo

    @Inject
    lateinit var transport: WatchDataLayerTransport

    override fun onMessageReceived(event: MessageEvent) {
        deliver(LinkPacket(event.sourceNodeId, event.path, event.data))
    }

    override fun onDataChanged(events: DataEventBuffer) {
        val packets = events.filter { it.type == DataEvent.TYPE_CHANGED }.mapNotNull { event ->
            val item = event.dataItem
            val data = item.data ?: return@mapNotNull null
            LinkPacket(item.uri.host.orEmpty(), item.uri.path.orEmpty(), data)
        }
        packets.forEach(::deliver)
    }

    private fun deliver(packet: LinkPacket) = runBlocking { transport.deliver(packet) }
}
