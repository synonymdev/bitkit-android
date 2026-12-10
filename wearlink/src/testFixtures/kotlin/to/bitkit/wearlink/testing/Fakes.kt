package to.bitkit.wearlink.testing

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.wearlink.LinkCrypto
import to.bitkit.wearlink.LinkError
import to.bitkit.wearlink.LinkKeyStore
import to.bitkit.wearlink.LinkNode
import to.bitkit.wearlink.LinkPacket
import to.bitkit.wearlink.LinkRecord
import to.bitkit.wearlink.LinkRecordStore
import to.bitkit.wearlink.LinkTransport
import to.bitkit.wearlink.ThrottleState
import to.bitkit.wearlink.ThrottleStore
import to.bitkit.wearlink.WatchAgreementKey
import java.security.KeyPair
import java.security.SecureRandom

/**
 * A phone and a watch joined in one process, for tests of both roles together. Delivery is asynchronous and in
 * order, as on the real carrier, and the test can cut the connection, or drop, alter and replay what travels.
 */
class FakeLinkNetwork(private val scope: CoroutineScope) {
    val phone = Endpoint("phone-node", "Phone")
    val watch = Endpoint("watch-node", "Watch")

    /** While false, one-shot messages fail and state documents wait. */
    var isConnected = true

    /** Whether the watch has Bitkit installed, and whether it is reached directly. */
    var hasWatchApp = true
    var isWatchNearby = true

    /** While true, storing a state document fails, as a Data Layer write that throws does. */
    var isStateWriteFailing = false

    /** While set, storing a state document waits for it before it stores or fails, as a slow Data Layer write does. */
    var stateWriteGate: CompletableDeferred<Unit>? = null

    /** Sees every packet on its way and returns what is delivered instead, or null to drop it. */
    var intercept: (Sent) -> ByteArray? = { it.payload }

    /** Everything that was handed to the carrier, in order. */
    val sent = mutableListOf<Sent>()

    /** URIs the phone asked the watch to open. */
    val opened = mutableListOf<String>()

    class Sent(val from: Endpoint, val path: String, val payload: ByteArray, val isState: Boolean)

    /** Connects again and delivers the latest state documents that waited, as the Data Layer does. */
    fun reconnect() {
        isConnected = true
        for (end in listOf(phone, watch)) {
            end.states.forEach { (path, payload) -> end.deliver(path, payload, isState = true) }
        }
    }

    /** Delivers [packet] again, as a carrier that replays old traffic would. */
    fun replay(packet: Sent) = packet.from.peer.enqueue(LinkPacket(packet.from.nodeId, packet.path, packet.payload))

    inner class Endpoint(val nodeId: String, private val name: String) : LinkTransport {
        internal val states = mutableMapOf<String, ByteArray>()
        private val inbox = Channel<LinkPacket>(Channel.UNLIMITED)
        private var receiver: (suspend (LinkPacket) -> Unit)? = null

        internal val peer: Endpoint get() = if (this === phone) watch else phone

        override suspend fun nodes(): List<LinkNode> {
            if (!isConnected) return emptyList()
            val isWatch = peer === watch
            val isNearby = !isWatch || isWatchNearby
            return listOf(LinkNode(peer.nodeId, peer.name, isNearby, hasApp = !isWatch || hasWatchApp))
        }

        override suspend fun send(nodeId: String, path: String, payload: ByteArray) {
            if (!isConnected || nodeId != peer.nodeId) throw LinkError.Unreachable()
            deliver(path, payload, isState = false)
        }

        override suspend fun putState(path: String, payload: ByteArray) {
            stateWriteGate?.await()
            if (isStateWriteFailing) throw LinkError.Unreachable()
            states[path] = payload
            if (isConnected) deliver(path, payload, isState = true)
        }

        override suspend fun deleteState(path: String) {
            states.remove(path)
        }

        override suspend fun open(nodeId: String, uri: String) {
            if (!isConnected) throw LinkError.Unreachable()
            opened += uri
        }

        override fun attach(receiver: suspend (LinkPacket) -> Unit) {
            this.receiver = receiver
            scope.launch { for (packet in inbox) runCatching { receiver(packet) } }
        }

        internal fun deliver(path: String, payload: ByteArray, isState: Boolean) {
            val packet = Sent(this, path, payload, isState)
            sent += packet
            val delivered = intercept(packet) ?: return
            peer.enqueue(LinkPacket(nodeId, path, delivered))
        }

        internal fun enqueue(packet: LinkPacket) {
            inbox.trySend(packet)
        }
    }
}

/** [LinkKeyStore] with the keys in memory and the JVM's AES-GCM, where a device has the platform's Keystore. */
class InMemoryLinkKeyStore(private val random: SecureRandom = SecureRandom()) : LinkKeyStore {
    val keys = mutableMapOf<String, ByteArray>()

    override fun import(alias: String, key: ByteArray) {
        keys[alias] = key.copyOf()
    }

    override fun encrypt(alias: String, plaintext: ByteArray, aad: ByteArray): ByteArray =
        LinkCrypto.seal(keys[alias] ?: throw LinkError.KeyFailure(), plaintext, aad, random)

    override fun decrypt(alias: String, blob: ByteArray, aad: ByteArray): ByteArray =
        LinkCrypto.open(keys[alias] ?: throw LinkError.KeyFailure(), blob, aad)

    override fun delete(alias: String) {
        keys.remove(alias)
    }

    override fun clear() = keys.clear()
}

class InMemoryRecordStore(initial: LinkRecord? = null) : LinkRecordStore {
    private val state = MutableStateFlow(initial)

    override val record: Flow<LinkRecord?> = state

    override suspend fun load(): LinkRecord? = state.value

    override suspend fun update(transform: (LinkRecord?) -> LinkRecord?): LinkRecord? {
        // A cancelled caller saves nothing, as with DataStore.
        currentCoroutineContext().ensureActive()
        state.update(transform)
        return state.value
    }
}

class InMemoryThrottleStore(var state: ThrottleState = ThrottleState()) : ThrottleStore {
    override suspend fun load(): ThrottleState = state

    override suspend fun save(state: ThrottleState) {
        this.state = state
    }
}

/**
 * [WatchAgreementKey] with a software key, where a watch has its Keystore. [attest] makes the certificate chain a
 * test wants the phone to see for the key and its challenge; by default there is none, as from a key store without
 * attestation.
 */
class SoftwareAgreementKey(
    private val random: SecureRandom = SecureRandom(),
    private val attest: (KeyPair, ByteArray) -> List<ByteArray> = { _, _ -> emptyList() },
) : WatchAgreementKey {
    var keyPair: KeyPair? = null
        private set
    var deletes = 0
        private set

    override fun create(challenge: ByteArray): WatchAgreementKey.Attested {
        val pair = LinkCrypto.generateKeyPair(random)
        keyPair = pair
        return WatchAgreementKey.Attested(pair.public.encoded, attest(pair, challenge))
    }

    override fun agree(peerPublicKey: ByteArray): ByteArray {
        val pair = keyPair ?: throw LinkError.KeyFailure()
        return LinkCrypto.agree(pair.private, LinkCrypto.decodePublicKey(peerPublicKey))
    }

    override fun delete() {
        keyPair = null
        deletes++
    }
}
