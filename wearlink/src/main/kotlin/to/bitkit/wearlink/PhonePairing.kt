package to.bitkit.wearlink

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import java.security.SecureRandom

/** What the phone's side of a pairing needs from the phone app. */
interface PhonePairingEnv {
    /** The application id, which the watch app shares. */
    val appId: String

    /** This install's random id, [Handshake.ID_BYTES] long. */
    suspend fun phoneId(): ByteArray

    /** The phone's name, shown on the watch next to the code. */
    val name: String

    val verifier: AttestationVerifier

    /**
     * Whether a seed may go to a watch whose key attestation was not verified. Only ever true in a debug build, for
     * the emulators, which have no hardware-backed keys.
     */
    val isUnverifiedTransferAllowed: Boolean

    val throttle: PairingThrottle

    /**
     * Whether the phone app has a PIN. A seed is only sent after the phone's user passed the app's own check, and
     * without a PIN there is none to pass, so such a phone sends no seed.
     */
    suspend fun isPinSet(): Boolean

    /**
     * Google's list of revoked attestation certificates, read now, or null when it cannot be read. Only asked for
     * a chain that was verified.
     */
    suspend fun attestationStatus(): AttestationStatusList?

    val keys: LinkKeyStore

    /** [WalletLink.secret] of the phone's wallet. The session zeroes it. */
    suspend fun walletSecret(): ByteArray

    /** The wallet to send. Read only once every check has passed, right before it is encrypted. */
    suspend fun seed(): SeedPayload
}

/**
 * The phone's side of the ceremony with the watch [node].
 *
 * 1. Hello: the phone commits to a fresh P-256 key. Reply: the watch's key, generated in its Keystore for this
 *    handshake, with its attestation, and whether the watch holds a wallet.
 * 2. The attestation is verified, and a verified chain is looked up in Google's list of revoked certificates; a
 *    listed chain, or a list that cannot be read, leaves the watch unverified. For a watch without a wallet, which
 *    is to receive the seed, an unverified watch ends the pairing here, before the phone has revealed its key, and
 *    so does a phone without a PIN. Otherwise the try is counted by the throttle.
 * 3. Reveal, key agreement, and the session keys from HKDF over the shared secret and the transcript. Both prove
 *    they hold the keys. A watch with a wallet must also prove it is this phone's wallet, and the phone proves the
 *    same to it.
 * 4. Both screens show the code; the pairing goes on once both users confirmed.
 * 5. Only for a watch without a wallet: the phone encrypts the seed to the session key, which exists only in this
 *    session's memory and in the watch's Keystore-held agreement, and waits for the watch's proof that it stored
 *    this wallet.
 */
class PhonePairing(
    transport: LinkTransport,
    incoming: Flow<LinkPacket>,
    private val node: LinkNode,
    private val env: PhonePairingEnv,
    random: SecureRandom = SecureRandom(),
) : PairingSession(transport, incoming, random) {
    private companion object {
        /** How many hellos in a row may fail to be sent before the watch counts as unreachable. */
        const val MAX_SEND_FAILURES = 5
    }

    override val role = LinkRole.Phone

    override suspend fun ceremony(): PairedLink {
        peerNodeId = node.id
        runSuspendCatching { transport.open(node.id, LinkPaths.PAIR_URI) }
        val keyPair = LinkCrypto.generateKeyPair(random)
        val publicKey = keyPair.public.encoded
        val commitNonce = bytes(Handshake.NONCE_BYTES)
        val hello = Hello(
            minVersion = Handshake.VERSION,
            maxVersion = Handshake.VERSION,
            appId = env.appId,
            phoneId = env.phoneId(),
            nonce = bytes(Handshake.NONCE_BYTES),
            commitment = Handshake.commitment(publicKey, commitNonce),
            name = env.name,
        ).encode()
        val replyBytes = helloUntilReply(hello)
        val reply = Reply.decode(replyBytes)
        if (reply.version != Handshake.VERSION) throw LinkError.UpdateRequired()
        val watchKey = LinkCrypto.decodePublicKey(reply.publicKey)
        val mode = if (reply.hasWallet) PairingMode.Proof else PairingMode.Transfer
        if (mode == PairingMode.Transfer && !env.isPinSet()) throw LinkError.PinRequired()
        val attested = env.verifier.verify(reply.chain, Handshake.attestationChallenge(hello), reply.publicKey)
        val verdict = checkStatus(attested, reply.chain)
        if (mode == PairingMode.Transfer) {
            if (verdict is AttestationVerdict.Unverified && !env.isUnverifiedTransferAllowed) {
                throw LinkError.AttestationFailed(verdict.failure)
            }
            env.throttle.begin()
        }
        val reveal = Reveal(publicKey, commitNonce).encode()
        send(LinkPaths.REVEAL, reveal)
        val shared = LinkCrypto.agree(keyPair.private, watchKey)
        val session = SessionKeys.derive(shared, Handshake.transcript(hello, replyBytes, reveal))
        shared.fill(0)
        keys = session
        val secret = env.walletSecret()
        try {
            prove(session, secret, mode)
            show(PairingState.Code(session.code, mode, reply.name, verdict))
            exchangeAccepts(session, mustAuthenticate = mode == PairingMode.Transfer)
            if (mode == PairingMode.Transfer) transfer(session, secret)
        } finally {
            secret.fill(0)
        }
        val pairingId = importKeys(session, env.keys)
        if (mode == PairingMode.Transfer) env.throttle.reset()
        return PairedLink(
            pairingId = pairingId,
            mode = mode,
            peerId = reply.watchId.toHex(),
            peerNodeId = node.id,
            peerName = reply.name,
            version = reply.version,
            attestation = verdict,
            isPeerLockSet = reply.isLockSet,
        )
    }

    private suspend fun checkStatus(verdict: AttestationVerdict, chain: List<ByteArray>): AttestationVerdict {
        if (verdict !is AttestationVerdict.Verified) return verdict
        val list = unlessCancelled { env.attestationStatus() }
            ?: return AttestationVerdict.Unverified(AttestationFailure.StatusUnknown)
        return if (list.lists(chain)) AttestationVerdict.Unverified(AttestationFailure.Revoked) else verdict
    }

    private suspend fun helloUntilReply(hello: ByteArray): ByteArray = coroutineScope {
        val sender = launch {
            var failures = 0
            while (true) {
                runSuspendCatching { send(LinkPaths.HELLO, hello) }
                    .onSuccess { failures = 0 }
                    .onFailure { if (++failures >= MAX_SEND_FAILURES) throw it }
                delay(Handshake.HELLO_INTERVAL)
            }
        }
        try {
            receive(LinkPaths.REPLY).payload
        } finally {
            sender.cancel()
        }
    }

    private suspend fun prove(session: SessionKeys, secret: ByteArray, mode: PairingMode) {
        val proof = if (mode == PairingMode.Proof) {
            WalletLink.proof(secret, LinkRole.Phone, session.transcript)
        } else {
            null
        }
        send(LinkPaths.CONFIRM, Confirm(session.keyMac(LinkRole.Phone), proof).encode())
        val confirm = Confirm.decode(receive(LinkPaths.CONFIRM).payload)
        if (!LinkCrypto.isEqual(confirm.keyMac, session.keyMac(LinkRole.Watch))) throw LinkError.KeyMismatch()
        if (mode != PairingMode.Proof) return
        val expected = WalletLink.proof(secret, LinkRole.Watch, session.transcript)
        val isSameWallet = confirm.walletProof?.let { LinkCrypto.isEqual(it, expected) } == true
        if (!isSameWallet) throw LinkError.DifferentWallet()
    }

    private suspend fun transfer(session: SessionKeys, secret: ByteArray) {
        show(PairingState.Transferring)
        val plaintext = env.seed().encode()
        val sealed = try {
            session.seal(LinkRole.Phone, LinkPaths.SEED, plaintext, random)
        } finally {
            plaintext.fill(0)
        }
        send(LinkPaths.SEED, sealed)
        val stored = Stored.decode(session.open(LinkRole.Watch, LinkPaths.STORED, receive(LinkPaths.STORED).payload))
        stored.failure?.let { throw LinkError.TransferFailed(it) }
        val expected = WalletLink.proof(secret, LinkRole.Watch, session.transcript)
        if (!LinkCrypto.isEqual(stored.walletProof, expected)) throw LinkError.TransferFailed(StoreFailure.Failed)
    }
}
