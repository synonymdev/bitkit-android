package to.bitkit.wearlink

import java.nio.ByteBuffer

/**
 * The two long-term keys of a pairing, in the platform's key store: imported once, never readable again. On Android
 * they are AES-256-GCM keys in AndroidKeyStore, usable while the device is locked, so an erase command can be read
 * on a locked watch. Every method fails with a [LinkError.KeyFailure], or [LinkError.Rejected] for bytes that are
 * not authentic.
 */
interface LinkKeyStore {
    /** Imports [key] as [alias], replacing any earlier one. The caller zeroes [key] afterwards. */
    fun import(alias: String, key: ByteArray)

    /** The IV followed by the ciphertext and tag. */
    fun encrypt(alias: String, plaintext: ByteArray, aad: ByteArray): ByteArray

    fun decrypt(alias: String, blob: ByteArray, aad: ByteArray): ByteArray

    fun delete(alias: String)

    /** Deletes every link key, as when no pairing is left that could own one. */
    fun clear()

    companion object {
        /** The alias of the key [role] encrypts with in the pairing [pairingId]. */
        fun alias(pairingId: String, role: LinkRole): String = "wearlink.$pairingId.${role.name.lowercase()}"
    }
}

/** The message counters of a pairing, which survive a restart. */
interface LinkCounters {
    /** The next counter to send under, stored before it is returned so it is never used twice. */
    suspend fun nextSend(): Long

    /** The highest counter taken at [path], or 0. */
    suspend fun received(path: String): Long

    suspend fun setReceived(path: String, counter: Long)
}

/**
 * Everything the two devices say after pairing travels in an envelope: a header in clear and the body encrypted with
 * AES-256-GCM under the writer's link key, with the header and the path as associated data. The counter orders
 * messages: at each path a reader takes only a counter higher than the last, so nothing is replayed, rolled back or
 * applied out of order, whatever the carrier does. A new pairing has new keys and a new id, so nothing of an earlier
 * one opens.
 */
class LinkChannel(
    private val role: LinkRole,
    private val pairingId: String,
    private val keys: LinkKeyStore,
    private val counters: LinkCounters,
) {
    companion object {
        private const val MAGIC = 0x424b574c // "BKWL"
        private const val HEADER_BYTES = Int.SIZE_BYTES + 2 + Handshake.PAIRING_ID_BYTES + Long.SIZE_BYTES
    }

    private val id = pairingId.hexToBytes()

    /** An envelope of [body] for [path], under the next counter. */
    suspend fun seal(path: String, body: ByteArray): Sealed {
        val counter = counters.nextSend()
        val header = header(role, counter)
        val blob = keys.encrypt(LinkKeyStore.alias(pairingId, role), body, header + path.encodeToByteArray())
        return Sealed(counter, header + blob)
    }

    /**
     * The body of [envelope] as it arrived at [path], or a [LinkError.Rejected] when it is not the peer's, not for
     * this pairing and path, or not newer than the last one taken there. The reader applies the body and then
     * [commit]s its counter, so a body whose effect a crash cut short is taken again when it is delivered again.
     */
    suspend fun open(path: String, envelope: ByteArray): Opened {
        if (envelope.size <= HEADER_BYTES) throw LinkError.Rejected("too short")
        val buffer = ByteBuffer.wrap(envelope, 0, HEADER_BYTES)
        if (buffer.getInt() != MAGIC) throw LinkError.Rejected("not an envelope")
        if (buffer.get().toInt() != Handshake.VERSION) throw LinkError.Rejected("another version")
        if (buffer.get().toInt() != role.peer.id) throw LinkError.Rejected("wrong writer")
        val pairing = ByteArray(Handshake.PAIRING_ID_BYTES).also { buffer.get(it) }
        if (!pairing.contentEquals(id)) throw LinkError.Rejected("another pairing")
        val counter = buffer.getLong()
        val header = envelope.copyOfRange(0, HEADER_BYTES)
        val blob = envelope.copyOfRange(HEADER_BYTES, envelope.size)
        val body = keys.decrypt(LinkKeyStore.alias(pairingId, role.peer), blob, header + path.encodeToByteArray())
        if (counter <= counters.received(path)) throw LinkError.Rejected("not newer")
        return Opened(counter, body)
    }

    /** Records that the envelope with [counter] at [path] was applied; nothing as old is taken there again. */
    suspend fun commit(path: String, counter: Long) = counters.setReceived(path, counter)

    private fun header(writer: LinkRole, counter: Long): ByteArray = ByteBuffer.allocate(HEADER_BYTES)
        .putInt(MAGIC)
        .put(Handshake.VERSION.toByte())
        .put(writer.id.toByte())
        .put(id)
        .putLong(counter)
        .array()

    class Sealed(val counter: Long, val envelope: ByteArray)

    class Opened(val counter: Long, val body: ByteArray)
}
