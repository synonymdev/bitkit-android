package to.bitkit.wearlink

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom

internal suspend inline fun <T> runSuspendCatching(crossinline block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (c: CancellationException) {
        throw c
    } catch (e: Throwable) {
        Result.failure(e)
    }

/**
 * One run of the pairing ceremony on one device. [run] is the whole ceremony as one sequence: each step waits for
 * exactly the message it expects from the one peer, so a message that is early, late, repeated or from another
 * device is never acted on. It ends once: with the pairing, or with the [LinkError] that ended it, after telling the
 * peer. Nothing of a session is reused by another.
 */
abstract class PairingSession internal constructor(
    protected val transport: LinkTransport,
    private val incoming: Flow<LinkPacket>,
    protected val random: SecureRandom,
) {
    private companion object {
        const val INBOX_CAPACITY = 32
        val ACCEPT_BODY = "accept".encodeToByteArray()
    }

    private val _state = MutableStateFlow<PairingState>(PairingState.Connecting)
    val state: StateFlow<PairingState> = _state.asStateFlow()

    private val cancelled = CompletableDeferred<Unit>()
    private val confirmed = CompletableDeferred<Boolean>()
    private val inbox = Channel<LinkPacket>(INBOX_CAPACITY, BufferOverflow.DROP_LATEST)

    /** The one device this session talks to, once known. */
    protected var peerNodeId: String? = null

    internal var keys: SessionKeys? = null

    protected abstract val role: LinkRole

    /**
     * This device's user says the code matches the other screen's. [isAuthenticated] is whether the phone's user
     * passed the phone's own authentication just now; a seed is only ever sent after a confirmation that says so.
     * It counts only while [code] is the code this session shows: no user can have compared any other.
     */
    fun confirm(code: String, isAuthenticated: Boolean = false) {
        val shown = _state.value as? PairingState.Code ?: return
        if (shown.code != code || !confirmed.complete(isAuthenticated)) return
        _state.update { if (it is PairingState.Code) it.copy(isConfirmed = true) else it }
    }

    /** This device's user ends the pairing. */
    fun cancel() {
        cancelled.complete(Unit)
    }

    /** Runs the ceremony to its end, at most [Handshake.TIMEOUT]. Throws the [LinkError] that ended it. */
    suspend fun run(): PairedLink = coroutineScope {
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { incoming.collect { inbox.trySend(it) } }
        var result: Result<PairedLink>? = null
        try {
            result = runSuspendCatching {
                if (cancelled.isCompleted) throw LinkError.Cancelled()
                withTimeoutOrNull(Handshake.TIMEOUT) { ceremony() } ?: throw LinkError.Timeout()
            }
        } finally {
            collector.cancel()
            val error = result.let { if (it == null) LinkError.Cancelled() else it.exceptionOrNull() }
            withContext(NonCancellable) {
                if (error != null) runSuspendCatching { tellPeer(error) }
                keys?.clear()
                runSuspendCatching { cleanUp() }
            }
        }
        checkNotNull(result).getOrThrow()
    }

    internal abstract suspend fun ceremony(): PairedLink

    internal open suspend fun cleanUp() = Unit

    protected fun show(state: PairingState) = _state.update { state }

    protected fun bytes(size: Int): ByteArray = ByteArray(size).also(random::nextBytes)

    protected suspend fun send(path: String, payload: ByteArray) {
        val nodeId = peerNodeId ?: throw LinkError.NotPaired()
        runSuspendCatching { transport.send(nodeId, path, payload) }
            .getOrElse { throw it as? LinkError ?: LinkError.Unreachable(it) }
    }

    /**
     * The next message at [path] from the peer, or from any device while none is known. Whatever else arrives goes to
     * [onOther] and is otherwise dropped. Ends with [LinkError.Cancelled] or [LinkError.PeerAborted].
     */
    protected suspend fun receive(path: String, onOther: suspend (LinkPacket) -> Unit = {}): LinkPacket {
        while (true) {
            val packet = select {
                cancelled.onAwait { throw LinkError.Cancelled() }
                inbox.onReceive { it }
            }
            if (peerNodeId != null && packet.nodeId != peerNodeId) continue
            if (packet.path == LinkPaths.ABORT && peerNodeId != null) throw LinkError.PeerAborted(abortReason(packet))
            if (packet.path == path) return packet
            onOther(packet)
        }
    }

    /** Runs [block], which waits for something outside the link, and gives up on it when the user cancels. */
    protected suspend fun <T> unlessCancelled(block: suspend () -> T): T = coroutineScope {
        val work = async { block() }
        select {
            cancelled.onAwait {
                work.cancel()
                throw LinkError.Cancelled()
            }
            work.onAwait { it }
        }
    }

    /**
     * Shows the code and waits until this device's user confirmed it and the peer's accept arrived, in either order.
     * This device's accept is sent the moment its user confirms. A seed transfer needs an authenticated confirmation
     * on the phone: [mustAuthenticate].
     */
    internal suspend fun exchangeAccepts(session: SessionKeys, mustAuthenticate: Boolean) {
        var isLocal = false
        var isPeer = false
        while (!isLocal || !isPeer) {
            select {
                cancelled.onAwait { throw LinkError.Cancelled() }
                if (!isLocal) {
                    confirmed.onAwait { isAuthenticated ->
                        if (mustAuthenticate && !isAuthenticated) throw LinkError.NotAuthorized()
                        send(LinkPaths.ACCEPT, session.seal(role, LinkPaths.ACCEPT, ACCEPT_BODY, random))
                        isLocal = true
                    }
                }
                inbox.onReceive { packet ->
                    if (packet.nodeId != peerNodeId) return@onReceive
                    if (packet.path == LinkPaths.ABORT) throw LinkError.PeerAborted(abortReason(packet))
                    if (packet.path != LinkPaths.ACCEPT || isPeer) return@onReceive
                    val body = session.open(role.peer, LinkPaths.ACCEPT, packet.payload)
                    if (!body.contentEquals(ACCEPT_BODY)) throw LinkError.Malformed()
                    isPeer = true
                }
            }
        }
    }

    /** Imports the two link keys under the pairing's id; from here on only the key store holds them. */
    internal fun importKeys(session: SessionKeys, store: LinkKeyStore): String {
        val pairingId = session.pairingId.toHex()
        store.import(LinkKeyStore.alias(pairingId, LinkRole.Phone), session.linkPhone)
        store.import(LinkKeyStore.alias(pairingId, LinkRole.Watch), session.linkWatch)
        return pairingId
    }

    private suspend fun tellPeer(error: Throwable) {
        val nodeId = peerNodeId ?: return
        val reason = when (error) {
            is LinkError.PeerAborted -> return
            is LinkError.Cancelled -> AbortReason.Cancelled
            is LinkError.DifferentWallet -> AbortReason.DifferentWallet
            is LinkError.UpdateRequired -> AbortReason.UpdateRequired
            // A status list that could not be read says nothing about the watch.
            is LinkError.AttestationFailed if error.failure == AttestationFailure.StatusUnknown -> AbortReason.Failed
            is LinkError.AttestationFailed -> AbortReason.Unverified
            else -> AbortReason.Failed
        }
        transport.send(nodeId, LinkPaths.ABORT, byteArrayOf(reason.ordinal.toByte()))
    }

    private fun abortReason(packet: LinkPacket): AbortReason =
        packet.payload.singleOrNull()?.let { AbortReason.entries.getOrNull(it.toInt()) } ?: AbortReason.Failed
}
