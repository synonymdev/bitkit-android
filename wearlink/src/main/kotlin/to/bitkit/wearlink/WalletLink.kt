package to.bitkit.wearlink

/**
 * What both holders of one wallet can derive from its BIP39 seed and nobody else can. It is how a watch that
 * already holds the phone's wallet proves it without the seed being sent again.
 */
object WalletLink {
    private val SECRET_LABEL = "bitkit wear link v1".encodeToByteArray()
    private val PROOF_LABEL = "bitkit wear link v1 proof".encodeToByteArray()

    /**
     * The link secret of the wallet with BIP39 [seed] (phrase and passphrase) on [network]: an HMAC-SHA256 of a
     * label and the network name, keyed with the seed, as `SparkSendKey.secret` is under another label.
     */
    fun secret(seed: ByteArray, network: String): ByteArray =
        LinkCrypto.hmac(seed, SECRET_LABEL, byteArrayOf(0), network.lowercase().encodeToByteArray())

    /**
     * [role]'s proof that it holds [secret], bound to one handshake by its [transcript] hash, so a proof is worth
     * nothing in another handshake or sent back to its writer.
     */
    fun proof(secret: ByteArray, role: LinkRole, transcript: ByteArray): ByteArray {
        val key = LinkCrypto.hkdf(secret, transcript, PROOF_LABEL, LinkCrypto.KEY_BYTES)
        return LinkCrypto.hmac(key, byteArrayOf(role.id.toByte()), transcript).also { key.fill(0) }
    }
}
