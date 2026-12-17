package to.bitkit.wearlink.testing

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import to.bitkit.wearlink.LinkError
import to.bitkit.wearlink.LinkNode
import to.bitkit.wearlink.LinkPacket
import to.bitkit.wearlink.LinkTransport
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

/**
 * A [LinkTransport] over one TCP connection on the loopback interface, for debug builds only: it lets a phone and a
 * watch emulator, which cannot pair over the Wear Data Layer without a Google account, run the link's real protocol
 * against each other, bridged by `adb forward` and `adb reverse` on the host. It lives in this module's test
 * fixtures, which only debug variants and tests depend on, so no release build contains it.
 *
 * The watch listens ([isServer]) and the phone connects. A stored state document is kept in memory and sent again
 * when the connection returns, which stands in for the Data Layer's delivery after a reconnect. The link's own
 * encryption and authentication are unchanged: this carrier is as untrusted as the real one.
 */
class SocketLinkTransport(
    private val isServer: Boolean,
    private val scope: CoroutineScope,
    private val port: Int = DEFAULT_PORT,
    private val onOpen: (String) -> Unit = {},
) : LinkTransport {
    companion object {
        const val DEFAULT_PORT = 47115
        const val NODE_ID = "debug-socket"
        private const val FRAME_MESSAGE = 1
        private const val FRAME_STATE = 2
        private const val FRAME_OPEN = 3
        private const val MAX_FRAME_BYTES = 256 * 1024
        private val RETRY_DELAY = 1.seconds
    }

    private val states = ConcurrentHashMap<String, ByteArray>()
    private val inbox = Channel<LinkPacket>(Channel.UNLIMITED)
    private val writeLock = Any()

    private val _nodeChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    override val nodeChanges: Flow<Unit> = _nodeChanges.asSharedFlow()

    @Volatile
    private var output: DataOutputStream? = null

    override suspend fun nodes(): List<LinkNode> =
        if (output == null) emptyList() else listOf(LinkNode(NODE_ID, "Debug socket", isNearby = true, hasApp = true))

    override suspend fun send(nodeId: String, path: String, payload: ByteArray) = write(FRAME_MESSAGE, path, payload)

    override suspend fun putState(path: String, payload: ByteArray) {
        states[path] = payload
        runCatching { write(FRAME_STATE, path, payload) }
    }

    override suspend fun deleteState(path: String) {
        states.remove(path)
    }

    override suspend fun open(nodeId: String, uri: String) = write(FRAME_OPEN, uri, ByteArray(0))

    override fun attach(receiver: suspend (LinkPacket) -> Unit) {
        scope.launch { for (packet in inbox) runCatching { receiver(packet) } }
        scope.launch(Dispatchers.IO) { if (isServer) serve() else connect() }
    }

    private suspend fun serve() {
        ServerSocket(port, 1, InetAddress.getLoopbackAddress()).use { server ->
            while (scope.isActive) runCatching { server.accept().use { read(it) } }
        }
    }

    private suspend fun connect() {
        while (scope.isActive) {
            runCatching { Socket(InetAddress.getLoopbackAddress(), port).use { read(it) } }
            delay(RETRY_DELAY)
        }
    }

    private fun read(socket: Socket) {
        val input = DataInputStream(socket.getInputStream().buffered())
        output = DataOutputStream(socket.getOutputStream().buffered())
        _nodeChanges.tryEmit(Unit)
        try {
            states.forEach { (path, payload) -> frame(FRAME_STATE, path, payload) }
            while (true) {
                val type = input.readUnsignedByte()
                val path = input.readUTF()
                val size = input.readInt()
                if (size !in 0..MAX_FRAME_BYTES) return
                val payload = ByteArray(size).also(input::readFully)
                if (type == FRAME_OPEN) onOpen(path) else inbox.trySend(LinkPacket(NODE_ID, path, payload))
            }
        } finally {
            output = null
            _nodeChanges.tryEmit(Unit)
        }
    }

    private suspend fun write(type: Int, path: String, payload: ByteArray) = withContext(Dispatchers.IO) {
        runCatching { frame(type, path, payload) }.getOrElse { throw LinkError.Unreachable(it) }
    }

    private fun frame(type: Int, path: String, payload: ByteArray) = synchronized(writeLock) {
        val out = output ?: throw LinkError.Unreachable()
        out.writeByte(type)
        out.writeUTF(path)
        out.writeInt(payload.size)
        out.write(payload)
        out.flush()
    }
}
