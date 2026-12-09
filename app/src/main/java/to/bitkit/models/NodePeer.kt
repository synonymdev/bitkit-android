package to.bitkit.models

import org.lightningdevkit.ldknode.PeerDetails
import to.bitkit.ext.ellipsisMiddle

data class NodePeer(
    val peerDetails: PeerDetails,
)

fun NodePeer.alias(): String = peerDetails.nodeId.ellipsisMiddle(16)
