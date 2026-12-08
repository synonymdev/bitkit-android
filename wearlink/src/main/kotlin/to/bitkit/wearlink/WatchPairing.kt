package to.bitkit.wearlink

import kotlinx.coroutines.flow.Flow
import java.security.SecureRandom

/**
 * The watch's key agreement key: a P-256 key that the watch's Keystore generates for one handshake, usable for a key
 * agreement and nothing else, and attested with the handshake's challenge. Its private half never leaves the
 * Keystore, so what the phone encrypts to the agreed secret can only be opened through this key.
 */
interface WatchAgreementKey {
    /** Generates the key for one handshake, replacing the last one, attested with [challenge]. */
    fun create(challenge: ByteArray): Attested

    /** The ECDH shared secret with [peerPublicKey] (X.509 encoded, already checked to be on P-256). */
    fun agree(peerPublicKey: ByteArray): ByteArray

    fun delete()

    /** [publicKey] is X.509 encoded; [chain] is the attestation's DER certificates, the key's own first. */
    class Attested(val publicKey: ByteArray, val chain: List<ByteArray>)
}

sealed interface SeedStoreResult {
    /** The seed is stored; [secret] is its [WalletLink.secret]. */
    class Stored(val secret: ByteArray) : SeedStoreResult

    class Refused(val failure: StoreFailure) : SeedStoreResult
}

/** What the watch's side of a pairing needs from the watch app. */
interface WatchPairingEnv {
    val appId: String

    /** This install's random id, [Handshake.ID_BYTES] long. */
    suspend fun watchId(): ByteArray

    /** The watch's model name, shown on the phone. */
    val name: String

    val agreementKey: WatchAgreementKey

    val keys: LinkKeyStore

    suspend fun isLockSet(): Boolean

    /** [WalletLink.secret] of the watch's wallet, or null when it holds none. The session zeroes it. */
    suspend fun walletSecret(): ByteArray?

    /** Checks and stores the received wallet as this watch's, in its seed store. */
    suspend fun storeSeed(seed: SeedPayload): SeedStoreResult
}

/**
 * The watch's side of the ceremony; [PhonePairing] describes the steps. It answers the first hello that arrives
 * while it runs, which is only while the watch shows its Pair screen, and from then on only that device. A seed is
 * taken once, only by a watch without a wallet, and only after the wearer confirmed the code.
 */
class WatchPairing(
    transport: LinkTransport,
    incoming: Flow<LinkPacket>,
    private val env: WatchPairingEnv,
    random: SecureRandom = SecureRandom(),
) : PairingSession(transport, incoming, random) {
    override val role = LinkRole.Watch

    override suspend fun ceremony(): PairedLink {
        val first = receive(LinkPaths.HELLO)
        val helloBytes = first.payload
        val hello = Hello.decode(helloBytes)
        peerNodeId = first.nodeId
        if (hello.appId != env.appId) throw LinkError.Malformed()
        if (Handshake.VERSION !in hello.minVersion..hello.maxVersion) throw LinkError.UpdateRequired()
        val secret = env.walletSecret()
        try {
            val session = agree(hello, helloBytes, hasWallet = secret != null)
            val mode = if (secret != null) PairingMode.Proof else PairingMode.Transfer
            prove(session, secret)
            show(PairingState.Code(session.code, mode, hello.name, attestation = null))
            exchangeAccepts(session, mustAuthenticate = false)
            if (secret == null) receiveSeed(session)
            return PairedLink(
                pairingId = importKeys(session, env.keys),
                mode = mode,
                peerId = hello.phoneId.toHex(),
                peerNodeId = first.nodeId,
                peerName = hello.name,
                version = Handshake.VERSION,
                attestation = null,
                isPeerLockSet = false,
            )
        } finally {
            secret?.fill(0)
        }
    }

    override suspend fun cleanUp() = env.agreementKey.delete()

    private suspend fun agree(hello: Hello, helloBytes: ByteArray, hasWallet: Boolean): SessionKeys {
        val key = env.agreementKey.create(Handshake.attestationChallenge(helloBytes))
        val replyBytes = Reply(
            version = Handshake.VERSION,
            watchId = env.watchId(),
            nonce = bytes(Handshake.NONCE_BYTES),
            hasWallet = hasWallet,
            publicKey = key.publicKey,
            chain = key.chain,
            name = env.name,
            isLockSet = env.isLockSet(),
        ).encode()
        send(LinkPaths.REPLY, replyBytes)
        val revealBytes = receive(LinkPaths.REVEAL) {
            // The phone repeats its hello until a reply reaches it.
            if (it.path == LinkPaths.HELLO && it.payload.contentEquals(helloBytes)) send(LinkPaths.REPLY, replyBytes)
        }.payload
        val reveal = Reveal.decode(revealBytes)
        val commitment = Handshake.commitment(reveal.publicKey, reveal.nonce)
        if (!LinkCrypto.isEqual(commitment, hello.commitment)) throw LinkError.KeyMismatch()
        LinkCrypto.decodePublicKey(reveal.publicKey)
        val shared = env.agreementKey.agree(reveal.publicKey)
        return SessionKeys.derive(shared, Handshake.transcript(helloBytes, replyBytes, revealBytes))
            .also {
                shared.fill(0)
                keys = it
            }
    }

    private suspend fun prove(session: SessionKeys, secret: ByteArray?) {
        val confirm = Confirm.decode(receive(LinkPaths.CONFIRM).payload)
        if (!LinkCrypto.isEqual(confirm.keyMac, session.keyMac(LinkRole.Phone))) throw LinkError.KeyMismatch()
        if (secret != null) {
            val expected = WalletLink.proof(secret, LinkRole.Phone, session.transcript)
            val isSameWallet = confirm.walletProof?.let { LinkCrypto.isEqual(it, expected) } == true
            if (!isSameWallet) throw LinkError.DifferentWallet()
        }
        val proof = secret?.let { WalletLink.proof(it, LinkRole.Watch, session.transcript) }
        send(LinkPaths.CONFIRM, Confirm(session.keyMac(LinkRole.Watch), proof).encode())
    }

    private suspend fun receiveSeed(session: SessionKeys) {
        show(PairingState.Transferring)
        val plaintext = session.open(LinkRole.Phone, LinkPaths.SEED, receive(LinkPaths.SEED).payload)
        val seed = try {
            SeedPayload.decode(plaintext)
        } finally {
            plaintext.fill(0)
        }
        val stored = when (val result = env.storeSeed(seed)) {
            is SeedStoreResult.Refused -> Stored(result.failure, ByteArray(0))
            is SeedStoreResult.Stored -> {
                val proof = WalletLink.proof(result.secret, LinkRole.Watch, session.transcript)
                result.secret.fill(0)
                Stored(null, proof)
            }
        }
        send(LinkPaths.STORED, session.seal(LinkRole.Watch, LinkPaths.STORED, stored.encode(), random))
        stored.failure?.let { throw LinkError.TransferFailed(it) }
    }
}
