package to.bitkit.wearlink

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * How bytes travel between the phone and the watch. The link treats it as an untrusted carrier: everything it
 * carries after the first handshake messages is authenticated by the link itself.
 *
 * Two kinds of delivery, as the Wear Data Layer offers them. [send] is a one-shot message that only arrives while
 * the peer is connected, and is never stored: the handshake and the wallet seed only ever travel this way.
 * [putState] stores one document per path and delivers the latest when the two reconnect; it carries only state the
 * link has encrypted, and never a seed.
 */
interface LinkTransport {
    /** The devices connected to this one. */
    suspend fun nodes(): List<LinkNode>

    /** Emits whenever the devices connected to this one, or which of them have Bitkit, may have changed. */
    val nodeChanges: Flow<Unit> get() = emptyFlow()

    /** Sends [payload] once; fails with [LinkError.Unreachable] when [nodeId] cannot be reached now. */
    suspend fun send(nodeId: String, path: String, payload: ByteArray)

    /** Stores [payload] as the document at [path], replacing the earlier one, for the peer to receive. */
    suspend fun putState(path: String, payload: ByteArray)

    suspend fun deleteState(path: String)

    /** Opens [uri] on [nodeId], as when the phone brings the watch app to the front. */
    suspend fun open(nodeId: String, uri: String)

    /** Hands everything that arrives, by either kind of delivery, to [receiver]. */
    fun attach(receiver: suspend (LinkPacket) -> Unit)
}

/**
 * A connected device. [isNearby] is whether it is reached directly rather than through the cloud, and [hasApp]
 * whether Bitkit is installed on it.
 */
data class LinkNode(
    val id: String,
    val name: String,
    val isNearby: Boolean,
    val hasApp: Boolean,
)

/** What arrived from [nodeId] at [path]. */
class LinkPacket(
    val nodeId: String,
    val path: String,
    val payload: ByteArray,
)

/** The two ends of a link. A message is always bound to the role that wrote it, so it cannot be sent back. */
enum class LinkRole(val id: Int) {
    Phone(1),
    Watch(2),
    ;

    val peer: LinkRole get() = if (this == Phone) Watch else Phone
}

object LinkPaths {
    const val ROOT = "/bitkit/v1"

    /** The handshake's one-shot messages. */
    const val PAIR = "$ROOT/pair"
    const val HELLO = "$PAIR/hello"
    const val REPLY = "$PAIR/reply"
    const val REVEAL = "$PAIR/reveal"
    const val CONFIRM = "$PAIR/confirm"
    const val ACCEPT = "$PAIR/accept"
    const val SEED = "$PAIR/seed"
    const val STORED = "$PAIR/stored"
    const val ABORT = "$PAIR/abort"

    /** The link the watch app opens its Pair screen for. */
    const val PAIR_URI = "bitkitwear://pair"

    /**
     * The link the watch app opens a handed-off payment request for, by its id alone: the request itself only ever
     * arrives authenticated, as [PAY_REQUEST], so any app may send the link and it opens nothing without one.
     */
    const val PAY_URI = "bitkitwear://pay"
    const val PAY_ID = "id"

    const val CONTROL = "p2w/control"
    const val SETTINGS = "p2w/settings"
    const val STATUS = "w2p/status"

    /** The one-shot messages of a payment handed from the phone to the watch, never stored by the carrier. */
    const val PAY_REQUEST = "p2w/pay"
    const val PAY_RESULT = "w2p/pay"

    /** The link that opens the handed-off request [id] on the watch. */
    fun payUri(id: String): String = "$PAY_URI?$PAY_ID=$id"

    /** The name of the guard document of [kind] (see [LinkGuards]) that [writer] writes. */
    fun guard(writer: LinkRole, kind: String): String = (if (writer == LinkRole.Phone) "p2w" else "w2p") + "/$kind"

    fun isPairing(path: String): Boolean = path.startsWith("$PAIR/")

    /** The path of the state document [name] of the pairing [pairingId]. */
    fun state(pairingId: String, name: String): String = "$ROOT/$pairingId/$name"

    /** The document name of a state [path], or null when it is not one of [pairingId]'s. */
    fun stateName(pairingId: String, path: String): String? =
        path.removePrefix("$ROOT/$pairingId/").takeIf { it != path }
}
