package to.bitkit.wearlink

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One device's end of the link after pairing: it seals and publishes this device's documents and takes the peer's.
 * Everything that arrives passes through [onPacket], one packet at a time. The handshake's messages are handed on
 * to [pairingPackets], for the pairing session that may be running.
 */
abstract class LinkEndpoint internal constructor(
    private val role: LinkRole,
    protected val transport: LinkTransport,
    protected val keys: LinkKeyStore,
    protected val store: LinkRecordStore,
    private val peer: PeerStateListener,
    protected val nowMs: () -> Long,
) {
    private val mutex = Mutex()
    private val _pairingPackets = MutableSharedFlow<LinkPacket>(extraBufferCapacity = PAIRING_BUFFER)
    val pairingPackets: Flow<LinkPacket> = _pairingPackets.asSharedFlow()

    val record: Flow<LinkRecord?> get() = store.record

    /**
     * Takes what arrived. Fails with a [LinkError] for anything that is not an authentic, new document of the
     * current pairing; such a packet changes nothing.
     */
    suspend fun onPacket(packet: LinkPacket) {
        if (LinkPaths.isPairing(packet.path)) {
            _pairingPackets.emit(packet)
            return
        }
        mutex.withLock {
            val record = store.load() ?: throw LinkError.NotPaired()
            val name = LinkPaths.stateName(record.pairingId, packet.path) ?: throw LinkError.Rejected("another pairing")
            val channel = channel(record.pairingId)
            val opened = channel.open(packet.path, packet.payload)
            if (!applyGuard(name, opened.body)) apply(record, name, opened.body, opened.counter)
            // A document that ended the pairing took its record with it.
            if (store.load()?.pairingId == record.pairingId) channel.commit(packet.path, opened.counter)
        }
    }

    internal abstract suspend fun apply(record: LinkRecord, name: String, body: ByteArray, counter: Long)

    private suspend fun applyGuard(name: String, body: ByteArray): Boolean {
        val nowSecs = nowMs() / MILLIS_PER_SEC
        when (name) {
            LinkPaths.guard(role.peer, LinkGuards.INVOICES) ->
                peer.applyInvoices(LinkGuards.bounded(InvoicesDoc.decode(body).invoices, nowSecs))
            LinkPaths.guard(role.peer, LinkGuards.QUICKPAY) -> peer.applyQuickPay(decode<QuickPayDoc>(body).validated())
            LinkPaths.guard(role.peer, LinkGuards.SENDS) ->
                peer.applySends(LinkGuards.boundedSends(decode<SendsDoc>(body).validated().sends, nowSecs))
            else -> return false
        }
        return true
    }

    /** Publishes this device's own unexpired invoices, so the peer refuses to pay them. */
    suspend fun publishInvoices(invoices: List<PeerInvoice>) =
        publishGuard(LinkGuards.INVOICES, InvoicesDoc(invoices).encode())

    /**
     * Publishes what this device spent under QuickPay on its own day, or with null, before it spent anything, a count
     * of [LinkGuards.NO_DAY], which replaces whatever an earlier pairing's peer kept.
     */
    suspend fun publishQuickPay(quickPay: QuickPayDoc?) =
        publishGuard(LinkGuards.QUICKPAY, encode(quickPay ?: QuickPayDoc(LinkGuards.NO_DAY, 0)))

    /**
     * Publishes this device's open sends, the newest [SendsDoc.MAX_SENDS]. Like the other guard documents, nothing
     * is published without a pairing, or while the phone waits for a removal.
     */
    suspend fun publishSends(sends: List<OpenSend>) = publishGuard(LinkGuards.SENDS, encode(SendsDoc(sends).newest()))

    private suspend fun publishGuard(kind: String, body: ByteArray): Unit = locked {
        val record = store.load()?.takeIf { it.removal == null } ?: return@locked
        publish(record, LinkPaths.guard(role, kind), body)
    }

    protected suspend fun <T> locked(block: suspend () -> T): T = mutex.withLock { block() }

    /**
     * Seals [body] as the document [name] and publishes it both ways: stored, so it arrives after a reconnect, and
     * sent at once, which fails silently when the peer is away. Returns the counter it went out under.
     */
    protected suspend fun publish(record: LinkRecord, name: String, body: ByteArray): Long {
        val path = LinkPaths.state(record.pairingId, name)
        val sealed = channel(record.pairingId).seal(path, body)
        transport.putState(path, sealed.envelope)
        runSuspendCatching { transport.send(record.peerNodeId, path, sealed.envelope) }
        return sealed.counter
    }

    /**
     * Seals [body] as the one-shot message [name] and sends it once, never stored by the carrier. Fails with
     * [LinkError.Unreachable] when the peer cannot be reached now.
     */
    protected suspend fun sendOnce(record: LinkRecord, name: String, body: ByteArray) {
        val path = LinkPaths.state(record.pairingId, name)
        transport.send(record.peerNodeId, path, channel(record.pairingId).seal(path, body).envelope)
    }

    /**
     * Replaces the record with the one of a pairing that just finished, dropping the keys of the one before and
     * whatever an earlier pairing's peer said for the guards.
     */
    protected suspend fun replace(link: PairedLink, nowMs: Long): LinkRecord {
        val old = store.load()
        val record = LinkRecord(
            pairingId = link.pairingId,
            peerId = link.peerId,
            peerNodeId = link.peerNodeId,
            peerName = link.peerName,
            pairedAtMs = nowMs,
            isSeedTransferred = link.mode == PairingMode.Transfer,
            keyLevel = (link.attestation as? AttestationVerdict.Verified)?.level,
            isPeerLockSet = link.isPeerLockSet,
            lastSeenMs = nowMs,
        )
        store.update { record }
        if (old?.pairingId != link.pairingId) {
            old?.let { deleteKeys(it.pairingId) }
            runSuspendCatching { peer.clearPeerState() }
        }
        return record
    }

    /**
     * Deletes the record, drops what the peer said for the guards, then deletes the documents [staleStates] this
     * device published and the keys. Each step runs whether or not the one before it failed.
     */
    protected suspend fun drop(record: LinkRecord, staleStates: List<String> = emptyList()) {
        store.update { if (it?.pairingId == record.pairingId) null else it }
        runSuspendCatching { peer.clearPeerState() }
        staleStates.forEach { name ->
            runSuspendCatching { transport.deleteState(LinkPaths.state(record.pairingId, name)) }
        }
        deleteKeys(record.pairingId)
    }

    private fun deleteKeys(pairingId: String) = LinkRole.entries.forEach {
        runCatching { keys.delete(LinkKeyStore.alias(pairingId, it)) }
    }

    private fun channel(pairingId: String) = LinkChannel(role, pairingId, keys, RecordCounters(store, pairingId))

    private companion object {
        /** How many handshake messages wait for a pairing session that is slow to collect them. */
        const val PAIRING_BUFFER = 32

        /** Milliseconds in a second, for the epoch seconds the guard documents carry. */
        const val MILLIS_PER_SEC = 1_000L
    }
}

/**
 * The phone's end: it publishes the control, settings and guard documents and reads the watch's status and guard
 * documents.
 *
 * [onSettingsMissed] is called, without waiting for it, when the watch reports that it has applied no settings
 * though some were published: the phone finished pairing and published before the watch had noted the pairing, so
 * the watch dropped them. The phone app then publishes its settings again.
 *
 * [onWatchPaired] is called, without waiting for it, at the first status of a pairing that says it stands: the watch
 * has noted the pairing, so guard documents the phone published before that, which the watch dropped, are published
 * again by the phone app. The carrier does not replay them by itself.
 *
 * [peer] takes the watch's guard documents (see [LinkGuards]).
 */
class PhoneLink(
    transport: LinkTransport,
    keys: LinkKeyStore,
    store: LinkRecordStore,
    peer: PeerStateListener,
    private val onSettingsMissed: () -> Unit = {},
    private val onWatchPaired: () -> Unit = {},
    nowMs: () -> Long,
) : LinkEndpoint(LinkRole.Phone, transport, keys, store, peer, nowMs) {
    private companion object {
        /** How many answers to handed-off requests wait for a collector that is slow to take them. */
        const val PAY_RESULT_BUFFER = 16
    }

    /** Notes the finished pairing with [link], replacing any earlier watch, and tells the watch it stands. */
    suspend fun onPaired(link: PairedLink): LinkRecord = locked {
        val record = replace(link, nowMs())
        publish(record, LinkPaths.CONTROL, encode(ControlDoc(ControlDoc.State.Paired)))
        record
    }

    /**
     * Publishes the phone's settings to the paired watch. [SettingsDoc.changedAtMs] is made later than the last one
     * sent, whatever the clock did. Nothing happens without a pairing, or while a removal waits.
     */
    suspend fun publishSettings(settings: SettingsDoc): Unit = locked {
        val record = store.load()?.takeIf { it.removal == null } ?: return@locked
        val changedAtMs = maxOf(settings.changedAtMs, record.settingsChangedAtMs + 1)
        val counter = publish(record, LinkPaths.SETTINGS, encode(settings.copy(changedAtMs = changedAtMs)))
        store.update {
            if (it?.pairingId != record.pairingId) return@update it
            it.copy(settingsSent = counter, settingsChangedAtMs = changedAtMs)
        }
    }

    private val _payResults = MutableSharedFlow<PayResultDoc>(extraBufferCapacity = PAY_RESULT_BUFFER)

    /** What the watch answered to the payment requests handed to it, as they arrive. */
    val payResults: Flow<PayResultDoc> = _payResults.asSharedFlow()

    /**
     * Hands the payment request [input] to the paired watch as the one-shot message [LinkPaths.PAY_REQUEST], under
     * [id]. Fails with [LinkError.NotPaired] without a pairing or while a removal waits, and with
     * [LinkError.Unreachable] when the watch cannot be reached now; nothing is stored for later.
     */
    suspend fun requestPay(id: String, input: String): Unit = locked {
        val record = store.load()?.takeIf { it.removal == null } ?: throw LinkError.NotPaired()
        sendOnce(record, LinkPaths.PAY_REQUEST, encode(PayRequestDoc(id, input)))
    }

    /** Opens [uri] on the paired watch, as the link to a handed-off request. */
    suspend fun openOnWatch(uri: String) {
        val record = store.load()?.takeIf { it.removal == null } ?: throw LinkError.NotPaired()
        transport.open(record.peerNodeId, uri)
    }

    /**
     * Asks the watch to forget the phone, and with [isErase] to delete its wallet too. The record stays, marked,
     * until the watch acknowledges or [forget] drops it: an erase is best effort, since a watch that never
     * reconnects never reads it.
     */
    suspend fun remove(isErase: Boolean): Unit = locked {
        val record = store.load() ?: throw LinkError.NotPaired()
        val state = if (isErase) ControlDoc.State.Erase else ControlDoc.State.Revoked
        val removal = if (isErase) Removal.Erase else Removal.Unpair
        store.update { if (it?.pairingId == record.pairingId) it.copy(removal = removal) else it }
        publish(record, LinkPaths.CONTROL, encode(ControlDoc(state)))
    }

    /**
     * Drops the pairing on the phone without waiting for the watch: a removal the user stopped waiting for, or the
     * phone's wallet being wiped or replaced. The watch is told it is revoked first, unless a removal already told
     * it more; the stored control document stays, so a watch that is away reads it when it returns.
     */
    suspend fun forget(): Unit = locked {
        val record = store.load() ?: return@locked
        if (record.removal == null) {
            runSuspendCatching { publish(record, LinkPaths.CONTROL, encode(ControlDoc(ControlDoc.State.Revoked))) }
        }
        drop(record, listOf(LinkPaths.SETTINGS) + guardStates(LinkRole.Phone))
    }

    override suspend fun apply(record: LinkRecord, name: String, body: ByteArray, counter: Long) {
        if (name == LinkPaths.PAY_RESULT) {
            _payResults.tryEmit(decode<PayResultDoc>(body))
            return
        }
        if (name != LinkPaths.STATUS) throw LinkError.Rejected("unknown document")
        val status = decode<StatusDoc>(body)
        if (status.state != StatusDoc.State.Paired) {
            drop(record, listOf(LinkPaths.SETTINGS, LinkPaths.CONTROL) + guardStates(LinkRole.Phone))
            return
        }
        store.update {
            if (it?.pairingId != record.pairingId) return@update it
            it.copy(
                settingsApplied = maxOf(it.settingsApplied, status.settingsCounter),
                isPeerLockSet = status.isLockSet,
                lastSeenMs = nowMs(),
            )
        }
        if (LinkPaths.state(record.pairingId, LinkPaths.STATUS) !in record.received) onWatchPaired()
        if (status.settingsCounter == 0L && record.settingsSent > 0) onSettingsMissed()
    }
}

/** What the watch app does with what the phone sends. */
interface WatchLinkListener : PeerStateListener {
    /** Adopts the phone's settings, by the same rules as the import of the phone's backup. */
    suspend fun applySettings(settings: SettingsDoc)

    /**
     * Notes durably that the wallet is to be deleted, so that from here on the deletion is finished even when the
     * app dies first. Fails when the note cannot be written; the erase is then not acknowledged and not run.
     */
    suspend fun prepareErase()

    /** Deletes the wallet from the watch, as the phone asked, after [prepareErase]. */
    suspend fun erase()

    /** The pairing ended; whatever the watch kept of the phone's pushes is dropped. */
    suspend fun onUnpaired()

    /**
     * The phone said the pairing stands, so it has noted it: guard documents the watch published before that were
     * dropped by the phone, and the watch app publishes them again. Called while the link handles a packet, so the
     * app publishes from elsewhere, not from inside the call.
     */
    fun onPhonePaired()

    /**
     * The phone's user handed [request] to the watch, already authenticated as the paired phone's and new. The app
     * keeps it for the link that brings it up on the review, or says why not; the answer goes back to the phone.
     * Called while the link handles a packet, so it only decides and stores, and never waits on the screen.
     */
    suspend fun onPayRequest(request: PayRequestDoc): PayResult = PayResult.Refused
}

/** What the watch reports about itself in its status. */
class WatchInfo(val appVersion: String, val isLockSet: Boolean)

/** The watch's end: it reads the control, settings and guard documents and publishes its status and its guards. */
class WatchLink(
    transport: LinkTransport,
    keys: LinkKeyStore,
    store: LinkRecordStore,
    private val listener: WatchLinkListener,
    private val info: suspend () -> WatchInfo,
    nowMs: () -> Long,
) : LinkEndpoint(LinkRole.Watch, transport, keys, store, listener, nowMs) {
    /** Notes the finished pairing with [link]; the watch keeps one phone, so it replaces any earlier one. */
    suspend fun onPaired(link: PairedLink): LinkRecord = locked {
        val record = replace(link, nowMs())
        publishStatus(record, StatusDoc.State.Paired)
        record
    }

    /**
     * Tells the phone what became of the handed-off request [id] after the watch first answered it, as when the
     * watch's app dropped it: busy for a send under way, refused where it could not show it. Nothing is sent
     * without a pairing, or when the phone is away.
     */
    suspend fun answerPay(id: String, result: PayResult): Unit = locked {
        val record = store.load() ?: return@locked
        runSuspendCatching { sendOnce(record, LinkPaths.PAY_RESULT, encode(PayResultDoc(id, result))) }
    }

    /** The wearer's unpair, also before the wallet is removed from the watch: tells the phone, then forgets it. */
    suspend fun unpair(): Unit = locked {
        val record = store.load() ?: return@locked
        end(record, StatusDoc.State.Unpaired)
    }

    override suspend fun apply(record: LinkRecord, name: String, body: ByteArray, counter: Long) {
        when (name) {
            LinkPaths.SETTINGS -> {
                val settings = decode<SettingsDoc>(body)
                listener.applySettings(settings)
                val updated = store.update {
                    if (it?.pairingId != record.pairingId) return@update it
                    it.copy(settingsApplied = counter, settingsChangedAtMs = settings.changedAtMs, lastSeenMs = nowMs())
                }
                if (updated != null) publishStatus(updated, StatusDoc.State.Paired)
            }
            LinkPaths.PAY_REQUEST -> {
                val request = decode<PayRequestDoc>(body)
                val result = if (request.isWellFormed()) listener.onPayRequest(request) else PayResult.Refused
                runSuspendCatching { sendOnce(record, LinkPaths.PAY_RESULT, encode(PayResultDoc(request.id, result))) }
            }
            LinkPaths.CONTROL -> when (decode<ControlDoc>(body).state) {
                ControlDoc.State.Paired -> {
                    store.update { if (it?.pairingId == record.pairingId) it.copy(lastSeenMs = nowMs()) else it }
                    listener.onPhonePaired()
                }
                ControlDoc.State.Revoked -> end(record, StatusDoc.State.Unpaired)
                ControlDoc.State.Erase -> {
                    // The phone withdraws the command once it is acknowledged, so the wipe is noted durably first:
                    // from then on it is finished at the next launch at the latest. A note that cannot be written
                    // ends this here, unacknowledged, and the command arrives again. The acknowledgement goes out
                    // before the wipe because the wipe takes the pairing, and with it the keys to say so.
                    listener.prepareErase()
                    runSuspendCatching { publishStatus(record, StatusDoc.State.Erased) }
                    listener.erase()
                    drop(record, guardStates(LinkRole.Watch))
                }
            }
            else -> throw LinkError.Rejected("unknown document")
        }
    }

    private suspend fun end(record: LinkRecord, state: StatusDoc.State) {
        runSuspendCatching { publishStatus(record, state) }
        drop(record, guardStates(LinkRole.Watch))
        listener.onUnpaired()
    }

    private suspend fun publishStatus(record: LinkRecord, state: StatusDoc.State) {
        val info = info()
        val status = StatusDoc(state, record.settingsApplied, info.appVersion, info.isLockSet)
        publish(record, LinkPaths.STATUS, encode(status))
    }
}

private fun guardStates(writer: LinkRole): List<String> = LinkGuards.KINDS.map { LinkPaths.guard(writer, it) }

private inline fun <reified T> encode(value: T): ByteArray = linkJson.encodeToString(value).encodeToByteArray()

private inline fun <reified T> decode(body: ByteArray): T =
    runCatching { linkJson.decodeFromString<T>(body.decodeToString()) }.getOrElse { throw LinkError.Malformed(it) }
