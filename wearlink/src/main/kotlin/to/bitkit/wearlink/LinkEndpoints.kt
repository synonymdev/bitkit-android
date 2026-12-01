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
            apply(record, name, opened.body, opened.counter)
            // A document that ended the pairing took its record with it.
            if (store.load()?.pairingId == record.pairingId) channel.commit(packet.path, opened.counter)
        }
    }

    internal abstract suspend fun apply(record: LinkRecord, name: String, body: ByteArray, counter: Long)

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

    /** Replaces the record with the one of a pairing that just finished, dropping the keys of the one before. */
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
        if (old != null && old.pairingId != link.pairingId) deleteKeys(old.pairingId)
        return record
    }

    /** Deletes the record, then the documents [staleStates] this device published, then the keys. */
    protected suspend fun drop(record: LinkRecord, vararg staleStates: String) {
        store.update { if (it?.pairingId == record.pairingId) null else it }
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
        const val PAIRING_BUFFER = 32
    }
}

/**
 * The phone's end: it publishes the control and settings documents and reads the watch's status.
 *
 * [onSettingsMissed] is called, without waiting for it, when the watch reports that it has applied no settings
 * though some were published: the phone finished pairing and published before the watch had noted the pairing, so
 * the watch dropped them. The phone app then publishes its settings again. It happens at most once per pairing.
 */
class PhoneLink(
    transport: LinkTransport,
    keys: LinkKeyStore,
    store: LinkRecordStore,
    private val onSettingsMissed: () -> Unit = {},
    private val nowMs: () -> Long,
) : LinkEndpoint(LinkRole.Phone, transport, keys, store) {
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
        drop(record, LinkPaths.SETTINGS)
    }

    override suspend fun apply(record: LinkRecord, name: String, body: ByteArray, counter: Long) {
        if (name != LinkPaths.STATUS) throw LinkError.Rejected("unknown document")
        val status = decode<StatusDoc>(body)
        if (status.state != StatusDoc.State.Paired) {
            drop(record, LinkPaths.SETTINGS, LinkPaths.CONTROL)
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
        if (status.settingsCounter == 0L && record.settingsSent > 0) onSettingsMissed()
    }
}

/** What the watch app does with what the phone sends. */
interface WatchLinkListener {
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
}

/** What the watch reports about itself in its status. */
class WatchInfo(val appVersion: String, val isLockSet: Boolean)

/** The watch's end: it reads the control and settings documents and publishes its status. */
class WatchLink(
    transport: LinkTransport,
    keys: LinkKeyStore,
    store: LinkRecordStore,
    private val listener: WatchLinkListener,
    private val info: suspend () -> WatchInfo,
    private val nowMs: () -> Long,
) : LinkEndpoint(LinkRole.Watch, transport, keys, store) {
    /** Notes the finished pairing with [link]; the watch keeps one phone, so it replaces any earlier one. */
    suspend fun onPaired(link: PairedLink): LinkRecord = locked {
        val record = replace(link, nowMs())
        publishStatus(record, StatusDoc.State.Paired)
        record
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
            LinkPaths.CONTROL -> when (decode<ControlDoc>(body).state) {
                ControlDoc.State.Paired -> store.update {
                    if (it?.pairingId == record.pairingId) it.copy(lastSeenMs = nowMs()) else it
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
                    drop(record)
                }
            }
            else -> throw LinkError.Rejected("unknown document")
        }
    }

    private suspend fun end(record: LinkRecord, state: StatusDoc.State) {
        runSuspendCatching { publishStatus(record, state) }
        drop(record)
        listener.onUnpaired()
    }

    private suspend fun publishStatus(record: LinkRecord, state: StatusDoc.State) {
        val info = info()
        val status = StatusDoc(state, record.settingsApplied, info.appVersion, info.isLockSet)
        publish(record, LinkPaths.STATUS, encode(status))
    }
}

private inline fun <reified T> encode(value: T): ByteArray = linkJson.encodeToString(value).encodeToByteArray()

private inline fun <reified T> decode(body: ByteArray): T =
    runCatching { linkJson.decodeFromString<T>(body.decodeToString()) }.getOrElse { throw LinkError.Malformed(it) }
