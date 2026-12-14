package to.bitkit.wearlink

import java.security.SecureRandom
import kotlin.time.Duration.Companion.seconds

/** The constants and messages of the pairing handshake. `docs/wear.md`, Pairing, describes the ceremony. */
object Handshake {
    /** The protocol version this build speaks; a hello carries the range, and the reply picks from it. */
    const val VERSION = 1
    const val ID_BYTES = 16
    const val NONCE_BYTES = 32
    const val PAIRING_ID_BYTES = 8
    const val CODE_DIGITS = 6

    /** How long a whole ceremony may take, from the hello to the last message. */
    val TIMEOUT = 90.seconds

    /** How often the phone repeats its hello until the watch's Pair screen is up and answers. */
    val HELLO_INTERVAL = 2.seconds

    internal const val MAX_KEY_BYTES = 256
    internal const val MAX_CERTIFICATE_BYTES = 8 * 1024
    internal const val MAX_CERTIFICATES = 10
    internal const val MAX_SEED_BYTES = 2 * 1024

    private val COMMIT_LABEL = "bitkit wear link v1 commit".encodeToByteArray()
    private val ATTEST_LABEL = "bitkit wear link v1 attest".encodeToByteArray()
    private val TRANSCRIPT_LABEL = "bitkit wear link v1 transcript".encodeToByteArray()

    /** The phone's commitment to its key agreement key, sent before it sees the watch's. */
    fun commitment(publicKey: ByteArray, nonce: ByteArray): ByteArray =
        LinkCrypto.sha256(COMMIT_LABEL, WireWriter().bytes(publicKey).bytes(nonce).toByteArray())

    /** The challenge the watch's key is attested with: it binds the attestation to this one hello. */
    fun attestationChallenge(hello: ByteArray): ByteArray = LinkCrypto.sha256(ATTEST_LABEL, hello)

    /** The hash of the three clear handshake messages, exactly as they were sent. */
    fun transcript(hello: ByteArray, reply: ByteArray, reveal: ByteArray): ByteArray =
        LinkCrypto.sha256(TRANSCRIPT_LABEL, WireWriter().bytes(hello).bytes(reply).bytes(reveal).toByteArray())
}

/** How a pairing links the two devices. */
enum class PairingMode {
    /** The watch already holds the phone's wallet and proves it; no seed is sent. */
    Proof,

    /** The watch holds no wallet, and the phone sends it the seed. */
    Transfer,
}

/** Phone to watch, in clear: the phone's identity for this pairing and its commitment to its key. */
internal class Hello(
    val minVersion: Int,
    val maxVersion: Int,
    val appId: String,
    val phoneId: ByteArray,
    val nonce: ByteArray,
    val commitment: ByteArray,
    val name: String,
) {
    fun encode(): ByteArray = WireWriter()
        .int(minVersion).int(maxVersion).string(appId).fixed(phoneId).fixed(nonce).fixed(commitment).string(name)
        .toByteArray()

    companion object {
        fun decode(bytes: ByteArray): Hello = WireReader(bytes).run {
            Hello(
                minVersion = int(),
                maxVersion = int(),
                appId = string(),
                phoneId = fixed(Handshake.ID_BYTES),
                nonce = fixed(Handshake.NONCE_BYTES),
                commitment = fixed(LinkCrypto.HASH_BYTES),
                name = string(),
            ).also { end() }
        }
    }
}

/**
 * Watch to phone, in clear: the watch's key agreement key, which lives in its Keystore, with the certificate chain
 * that attests it, and whether the watch holds a wallet.
 */
internal class Reply(
    val version: Int,
    val watchId: ByteArray,
    val nonce: ByteArray,
    val hasWallet: Boolean,
    val publicKey: ByteArray,
    val chain: List<ByteArray>,
    val name: String,
    val isLockSet: Boolean,
) {
    fun encode(): ByteArray = WireWriter()
        .int(version).fixed(watchId).fixed(nonce).bool(hasWallet).bytes(publicKey).list(chain).string(name)
        .bool(isLockSet)
        .toByteArray()

    companion object {
        fun decode(bytes: ByteArray): Reply = WireReader(bytes).run {
            Reply(
                version = int(),
                watchId = fixed(Handshake.ID_BYTES),
                nonce = fixed(Handshake.NONCE_BYTES),
                hasWallet = bool(),
                publicKey = bytes(Handshake.MAX_KEY_BYTES),
                chain = list(Handshake.MAX_CERTIFICATES, Handshake.MAX_CERTIFICATE_BYTES),
                name = string(),
                isLockSet = bool(),
            ).also { end() }
        }
    }
}

/** Phone to watch, in clear: the key the hello committed to. */
internal class Reveal(val publicKey: ByteArray, val nonce: ByteArray) {
    fun encode(): ByteArray = WireWriter().bytes(publicKey).fixed(nonce).toByteArray()

    companion object {
        fun decode(bytes: ByteArray): Reveal = WireReader(bytes).run {
            Reveal(bytes(Handshake.MAX_KEY_BYTES), fixed(Handshake.NONCE_BYTES)).also { end() }
        }
    }
}

/** Both ways: proof of having derived the session keys and, between two holders of one wallet, of the wallet. */
internal class Confirm(val keyMac: ByteArray, val walletProof: ByteArray?) {
    fun encode(): ByteArray = WireWriter().fixed(keyMac).bytes(walletProof ?: ByteArray(0)).toByteArray()

    companion object {
        fun decode(bytes: ByteArray): Confirm = WireReader(bytes).run {
            val keyMac = fixed(LinkCrypto.HASH_BYTES)
            val proof = bytes(LinkCrypto.HASH_BYTES)
            if (proof.isNotEmpty() && proof.size != LinkCrypto.HASH_BYTES) throw LinkError.Malformed()
            Confirm(keyMac, proof.takeIf { it.isNotEmpty() }).also { end() }
        }
    }
}

/** The wallet as the phone sends it, inside the session's encryption only. [toString] prints nothing of it. */
class SeedPayload(val network: String, val mnemonic: String, val passphrase: String?) {
    override fun toString(): String = "SeedPayload(***)"

    internal fun encode(): ByteArray = WireWriter()
        .string(network).string(mnemonic).bool(passphrase != null).string(passphrase.orEmpty())
        .toByteArray()

    internal companion object {
        fun decode(bytes: ByteArray): SeedPayload = WireReader(bytes).run {
            val network = string()
            val mnemonic = string(Handshake.MAX_SEED_BYTES)
            val hasPassphrase = bool()
            val passphrase = string(Handshake.MAX_SEED_BYTES)
            SeedPayload(network, mnemonic, passphrase.takeIf { hasPassphrase }).also { end() }
        }
    }
}

/** Watch to phone, encrypted: whether the seed was stored, and the proof that it is the phone's wallet. */
internal class Stored(val failure: StoreFailure?, val walletProof: ByteArray) {
    fun encode(): ByteArray = WireWriter().byte(failure?.let { it.ordinal + 1 } ?: 0).bytes(walletProof).toByteArray()

    companion object {
        fun decode(bytes: ByteArray): Stored = WireReader(bytes).run {
            val code = byte()
            val failure = if (code == 0) null else StoreFailure.entries.getOrNull(code - 1) ?: StoreFailure.Failed
            Stored(failure, bytes(LinkCrypto.HASH_BYTES)).also { end() }
        }
    }
}

/**
 * The keys of one handshake, derived with HKDF-SHA256 from the ECDH shared secret, salted with the transcript hash.
 * The handshake keys encrypt the accepts and the seed and are dropped with the session; the link keys go into each
 * device's key store as the pairing's long-term keys. One key per direction.
 */
internal class SessionKeys private constructor(
    val transcript: ByteArray,
    private val handshakePhone: ByteArray,
    private val handshakeWatch: ByteArray,
    private val confirm: ByteArray,
    val linkPhone: ByteArray,
    val linkWatch: ByteArray,
    val pairingId: ByteArray,
    val code: String,
) {
    companion object {
        private val INFO = "bitkit wear link v1 keys".encodeToByteArray()
        private const val CODE_BYTES = 4
        private const val CODE_RANGE = 1_000_000L
        private const val UINT_MASK = 0xffffffffL

        fun derive(shared: ByteArray, transcript: ByteArray): SessionKeys {
            val size = LinkCrypto.KEY_BYTES
            val okm = LinkCrypto.hkdf(shared, transcript, INFO, size * 5 + Handshake.PAIRING_ID_BYTES + CODE_BYTES)
            val reader = WireReader(okm)
            val keys = SessionKeys(
                transcript = transcript,
                handshakePhone = reader.fixed(size),
                handshakeWatch = reader.fixed(size),
                confirm = reader.fixed(size),
                linkPhone = reader.fixed(size),
                linkWatch = reader.fixed(size),
                pairingId = reader.fixed(Handshake.PAIRING_ID_BYTES),
                code = (reader.int().toLong() and UINT_MASK).rem(CODE_RANGE).toString()
                    .padStart(Handshake.CODE_DIGITS, '0'),
            )
            okm.fill(0)
            return keys
        }
    }

    fun keyMac(role: LinkRole): ByteArray = LinkCrypto.hmac(confirm, byteArrayOf(role.id.toByte()), transcript)

    /** Encrypts a handshake message of [role] for [path]; the transcript and the path are bound to it. */
    fun seal(role: LinkRole, path: String, plaintext: ByteArray, random: SecureRandom): ByteArray =
        LinkCrypto.seal(handshakeKey(role), plaintext, aad(path), random)

    fun open(role: LinkRole, path: String, blob: ByteArray): ByteArray =
        LinkCrypto.open(handshakeKey(role), blob, aad(path))

    fun clear() = listOf(handshakePhone, handshakeWatch, confirm, linkPhone, linkWatch).forEach { it.fill(0) }

    private fun handshakeKey(role: LinkRole) = if (role == LinkRole.Phone) handshakePhone else handshakeWatch

    private fun aad(path: String) = WireWriter().fixed(transcript).string(path).toByteArray()
}

/** What a finished pairing leaves, besides the two link keys now in the key store under [pairingId]. */
class PairedLink(
    val pairingId: String,
    val mode: PairingMode,
    val peerId: String,
    val peerNodeId: String,
    val peerName: String,
    val version: Int,
    /** The phone's verdict on the watch's key; null on the watch, which attests nothing of the phone. */
    val attestation: AttestationVerdict?,
    val isPeerLockSet: Boolean,
)

/** What a pairing shows while it runs; it ends by returning a [PairedLink] or throwing a [LinkError]. */
sealed interface PairingState {
    /** Waiting for the other device. */
    data object Connecting : PairingState

    /**
     * Both screens show [code]; each user confirms that the two match. [attestation] is the phone's verdict on the
     * watch's key, null on the watch.
     */
    data class Code(
        val code: String,
        val mode: PairingMode,
        val peerName: String,
        val attestation: AttestationVerdict?,
        val isConfirmed: Boolean = false,
    ) : PairingState

    /** The seed is on its way to the watch's key store. */
    data object Transferring : PairingState
}
